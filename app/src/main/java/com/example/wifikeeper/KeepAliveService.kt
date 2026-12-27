package com.example.wifikeeper

import android.Manifest
import android.annotation.TargetApi
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.ScanResult
import android.net.wifi.SupplicantState
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class KeepAliveService : Service() {

    private lateinit var wifi: WifiManager
    private lateinit var cm: ConnectivityManager
    private var wifiLock: WifiManager.WifiLock? = null
    private var cpuLock: PowerManager.WakeLock? = null
    private var exec: ScheduledExecutorService? = null
    private val prefs by lazy { getSharedPreferences("wk", MODE_PRIVATE) }

    private var started = false
    private var wifiNetwork: Network? = null
    private var callbackWifiInfo: WifiInfo? = null
    private var callbackRegistered = false
    private var receiverRegistered = false

    private var failures = 0
    private var lastConfigKey: String? = null
    private var lastSuggestion: WifiNetworkSuggestion? = null
    private var configNote: String? = null
    private var lastConnectAttemptMs = 0L
    private val scanTimestamps = ArrayDeque<Long>()

    private data class WifiStatus(
        val connected: Boolean,
        val ssid: String?,
        val ssidUnknown: Boolean,
        val speedMbps: Int,
        val rssi: Int,
        val freqMhz: Int
    )

    private val callback: ConnectivityManager.NetworkCallback =
        if (Build.VERSION.SDK_INT >= 31) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onAvailable(network: Network) = handleNetworkAvailable(network)
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                    handleCapabilitiesChanged(network, caps)
                override fun onLost(network: Network) = handleNetworkLost(network)
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = handleNetworkAvailable(network)
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                    handleCapabilitiesChanged(network, caps)
                override fun onLost(network: Network) = handleNetworkLost(network)
            }
        }

    private val wifiReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiManager.SCAN_RESULTS_AVAILABLE_ACTION -> post { onScanResultsAvailable() }
                WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)
                    if (state == WifiManager.WIFI_STATE_ENABLED) {
                        post { applyConfigAndWatch(forceScan = true) }
                    } else if (state == WifiManager.WIFI_STATE_DISABLED) {
                        post {
                            releaseWifiLock()
                            say("Wi-Fi turned off")
                            if (Build.VERSION.SDK_INT < 29) {
                                @Suppress("DEPRECATION")
                                runCatching { wifi.isWifiEnabled = true }
                            }
                        }
                    }
                }
                WifiManager.NETWORK_STATE_CHANGED_ACTION,
                Intent.ACTION_SCREEN_ON -> post {
                    applyConfigAndWatch(forceScan = intent.action == Intent.ACTION_SCREEN_ON)
                }
            }
        }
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
        val initialNotif = notif("Starting...")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, initialNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, initialNotif)
        }
        if (!started) {
            start()
        } else if (intent?.action == ACTION_APPLY_CONFIG) {
            post { applyConfigAndWatch(forceScan = true) }
        }
        return START_STICKY
    }

    @Suppress("DEPRECATION")
    private fun start() {
        started = true
        cpuLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wk:cpu")
            .apply { setReferenceCounted(false); acquire() }

        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "wk:hp").apply {
            setReferenceCounted(false)
        }

        cm.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            callback
        )
        callbackRegistered = true

        val filter = IntentFilter().apply {
            addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(wifiReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(wifiReceiver, filter)
        }
        receiverRegistered = true

        exec = Executors.newSingleThreadScheduledExecutor().also {
            it.execute { applyConfigAndWatch(forceScan = true) }
            it.scheduleWithFixedDelay({ tick() }, 3, KEEP_ALIVE_SEC, TimeUnit.SECONDS)
        }
    }

    private fun acquireWifiLock() {
        runCatching {
            wifiLock?.let { if (!it.isHeld) it.acquire() }
        }
    }

    private fun releaseWifiLock() {
        runCatching {
            wifiLock?.let { if (it.isHeld) it.release() }
        }
    }

    private fun post(block: () -> Unit) {
        try {
            exec?.execute {
                try {
                    block()
                } catch (_: Exception) {
                    // keep service executor alive
                }
            }
        } catch (_: RejectedExecutionException) {
            // shutting down
        }
    }

    private fun handleNetworkAvailable(network: Network) {
        post {
            wifiNetwork = network
            failures = 0
            acquireWifiLock()
            tick()
        }
    }

    private fun handleCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return
        val info = if (Build.VERSION.SDK_INT >= 29) caps.transportInfo as? WifiInfo else null
        post {
            wifiNetwork = network
            if (info != null) callbackWifiInfo = info
            if (failures > 0 && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                failures = 0
                tick()
            }
        }
    }

    private fun handleNetworkLost(network: Network) {
        post {
            // Ignore stale network teardown if another Wi-Fi network is already active.
            val active = findActiveWifiNetwork()
            if (active != null && active != network) {
                wifiNetwork = active
                return@post
            }
            if (wifiNetwork == network || active == null) {
                wifiNetwork = null
                callbackWifiInfo = null
            }
            failures = 0
            releaseWifiLock()
            say("Wi-Fi lost — watching for hotspot...")
            applyConfigAndWatch(forceScan = true)
        }
    }

    private fun applyConfigAndWatch(forceScan: Boolean) {
        val (ssid, pass, wpa3) = readConfig()
        ensureNetworkConfigured(ssid, pass, wpa3)
        val status = currentWifiStatus()
        if (!status.connected || isWrongSsid(ssid, status)) {
            releaseWifiLock()
            maybeStartScan(forceImmediate = forceScan)
            checkVisibleHotspotAndConnect(ssid, pass)
        } else {
            acquireWifiLock()
            tick()
        }
    }

    private fun onScanResultsAvailable() {
        val (ssid, pass, _) = readConfig()
        val status = currentWifiStatus()
        if (!status.connected || isWrongSsid(ssid, status)) {
            checkVisibleHotspotAndConnect(ssid, pass)
        }
    }

    private fun tick() {
        try {
            val (ssid, pass, wpa3) = readConfig()
            ensureNetworkConfigured(ssid, pass, wpa3)
            val status = currentWifiStatus()

            if (!status.connected || isWrongSsid(ssid, status)) {
                failures = 0
                releaseWifiLock()
                maybeStartScan(forceImmediate = false)
                checkVisibleHotspotAndConnect(ssid, pass)
                return
            }

            acquireWifiLock()
            val pingMs = probeInternetMs()
            if (pingMs >= 0) {
                failures = 0
                say(formatOnlineStatus(status, pingMs))
            } else {
                failures++
                val label = status.ssid ?: ssid.ifEmpty { "Wi-Fi" }
                // Never call reportNetworkConnectivity(false): keep the Wi-Fi link connected even if mobile data pauses.
                say("Wi-Fi OK ($label), waiting for internet ($failures)")
            }
        } catch (_: Exception) {
            // never let the scheduled task die
        }
    }

    private fun formatOnlineStatus(status: WifiStatus, pingMs: Long): String {
        val parts = mutableListOf("Online OK")
        if (status.speedMbps > 0) parts += "${status.speedMbps} Mbps"
        when {
            status.freqMhz in 2400..2500 -> parts += "2.4 GHz"
            status.freqMhz in 4900..5900 -> parts += "5 GHz"
        }
        if (status.rssi in -120..-1) parts += "${status.rssi} dBm"
        parts += "${pingMs}ms"
        parts += SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val base = parts.joinToString(" • ")
        return if (configNote != null) "$base ($configNote)" else base
    }

    private fun readConfig(): Triple<String, String, Boolean> = Triple(
        (prefs.getString("ssid", "") ?: "").trim(),
        prefs.getString("pass", "") ?: "",
        prefs.getBoolean("wpa3", false)
    )

    private fun isWrongSsid(targetSsid: String, status: WifiStatus): Boolean {
        if (targetSsid.isEmpty() || status.ssidUnknown || status.ssid.isNullOrEmpty()) return false
        return status.ssid != targetSsid
    }

    @Suppress("DEPRECATION")
    private fun currentWifiStatus(): WifiStatus {
        val activeWifiNet = findActiveWifiNetwork()
        if (activeWifiNet != null) wifiNetwork = activeWifiNet

        val info = callbackWifiInfo ?: runCatching { wifi.connectionInfo }.getOrNull()
        val hasTransport = activeWifiNet != null
        val supplicantConnected = info != null &&
            info.networkId != -1 &&
            info.supplicantState == SupplicantState.COMPLETED

        val connected = hasTransport || supplicantConnected
        val rawSsid = info?.ssid?.trim()?.trim('"')
        val ssidUnknown = rawSsid.isNullOrEmpty() ||
            rawSsid.equals("<unknown ssid>", ignoreCase = true) ||
            rawSsid == "0x"

        return WifiStatus(
            connected = connected,
            ssid = if (ssidUnknown) null else rawSsid,
            ssidUnknown = ssidUnknown,
            speedMbps = info?.linkSpeed ?: -1,
            rssi = info?.rssi ?: -127,
            freqMhz = info?.frequency ?: -1
        )
    }

    private fun findActiveWifiNetwork(): Network? {
        if (Build.VERSION.SDK_INT >= 23) {
            cm.activeNetwork?.let { net ->
                val caps = cm.getNetworkCapabilities(net)
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return net
            }
        }
        @Suppress("DEPRECATION")
        for (net in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(net)
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return net
        }
        return wifiNetwork?.takeIf {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    private fun probeInternetMs(): Long {
        // 1) Lightweight valid UDP DNS query packet (keeps hotspot NAT & Wi-Fi active without port-scan-like TCP RSTs).
        for (dnsHost in listOf("1.1.1.1", "8.8.8.8")) {
            val start = SystemClock.elapsedRealtime()
            try {
                DatagramSocket().use { sock ->
                    sock.soTimeout = 2500
                    val addr = InetAddress.getByName(dnsHost)
                    val out = DatagramPacket(DNS_QUERY_GSTATIC, DNS_QUERY_GSTATIC.size, addr, 53)
                    sock.send(out)
                    val buf = ByteArray(256)
                    val resp = DatagramPacket(buf, buf.size)
                    sock.receive(resp)
                    if (resp.length >= 12) {
                        return (SystemClock.elapsedRealtime() - start).coerceAtLeast(1L)
                    }
                }
            } catch (_: Exception) {
                // try next resolver or HTTPS fallback
            }
        }
        // 2) HTTPS fallback in case direct UDP 53 is blocked by carrier.
        val start = SystemClock.elapsedRealtime()
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("https://connectivitycheck.gstatic.com/generate_204").openConnection() as HttpURLConnection).apply {
                connectTimeout = 2500
                readTimeout = 2500
                useCaches = false
                instanceFollowRedirects = false
                setRequestProperty("Connection", "close")
            }
            if (conn.responseCode in 200..299) {
                (SystemClock.elapsedRealtime() - start).coerceAtLeast(1L)
            } else {
                -1L
            }
        } catch (_: Exception) {
            -1L
        } finally {
            conn?.disconnect()
        }
    }

    private fun ensureNetworkConfigured(ssid: String, pass: String, wpa3: Boolean) {
        if (ssid.isEmpty()) {
            configNote = null
            return
        }
        val key = "$ssid\u0000$pass\u0000$wpa3"
        if (key == lastConfigKey) return

        if (Build.VERSION.SDK_INT >= 29) {
            registerSuggestion(ssid, pass, wpa3, key)
        } else {
            ensureLegacyWifiConfig(ssid, pass)
            lastConfigKey = key
        }
    }

    @TargetApi(29)
    private fun registerSuggestion(ssid: String, pass: String, wpa3: Boolean, key: String) {
        val builder = WifiNetworkSuggestion.Builder()
            .setSsid(ssid)
            .setPriority(100)
            .setIsAppInteractionRequired(false)
        if (pass.isNotEmpty()) {
            if (wpa3) builder.setWpa3Passphrase(pass) else builder.setWpa2Passphrase(pass)
        }
        val suggestion = builder.build()

        lastSuggestion?.let { prev ->
            runCatching { wifi.removeNetworkSuggestions(listOf(prev)) }
        }
        val status = wifi.addNetworkSuggestions(listOf(suggestion))
        when (status) {
            WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS,
            WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_DUPLICATE -> {
                lastSuggestion = suggestion
                lastConfigKey = key
                configNote = null
            }
            WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_APP_DISALLOWED -> {
                lastSuggestion = suggestion
                lastConfigKey = key
                configNote = "Tap 'Save to TV Wi-Fi' once"
            }
            else -> {
                configNote = "Suggestion err $status"
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun ensureLegacyWifiConfig(ssid: String, pass: String): Int {
        val quotedSsid = "\"$ssid\""
        val existing = runCatching { wifi.configuredNetworks }.getOrNull()
            ?.firstOrNull { it.SSID == quotedSsid }

        val cfg = android.net.wifi.WifiConfiguration().apply {
            SSID = quotedSsid
            if (pass.isEmpty()) {
                allowedKeyManagement.set(android.net.wifi.WifiConfiguration.KeyMgmt.NONE)
            } else {
                preSharedKey = "\"$pass\""
                allowedKeyManagement.set(android.net.wifi.WifiConfiguration.KeyMgmt.WPA_PSK)
            }
            if (existing != null) networkId = existing.networkId
        }

        val netId = if (existing != null) {
            val updated = wifi.updateNetwork(cfg)
            if (updated != -1) updated else existing.networkId
        } else {
            wifi.addNetwork(cfg)
        }

        if (netId != -1) {
            wifi.enableNetwork(netId, true)
            wifi.saveConfiguration()
            configNote = null
        } else {
            configNote = "Could not save Wi-Fi config"
        }
        return netId
    }

    private fun hasLocationPermission(): Boolean =
        Build.VERSION.SDK_INT < 23 ||
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private fun maybeStartScan(forceImmediate: Boolean) {
        if (!wifi.isWifiEnabled || !hasLocationPermission()) return
        val now = SystemClock.elapsedRealtime()
        while (scanTimestamps.isNotEmpty() && now - scanTimestamps.first() > SCAN_WINDOW_MS) {
            scanTimestamps.removeFirst()
        }
        val lastScan = scanTimestamps.lastOrNull() ?: 0L
        val minGap = if (forceImmediate) 5_000L else SCAN_GAP_MS
        if (scanTimestamps.size >= MAX_SCANS_IN_WINDOW || now - lastScan < minGap) return

        try {
            if (wifi.startScan()) {
                scanTimestamps.addLast(now)
            }
        } catch (_: SecurityException) {
            // Android 11+ restricts background startScan unless in foreground; passive scan receiver still works.
        }
    }

    private fun checkVisibleHotspotAndConnect(ssid: String, pass: String) {
        if (!wifi.isWifiEnabled) {
            if (Build.VERSION.SDK_INT < 29) {
                @Suppress("DEPRECATION")
                runCatching { wifi.isWifiEnabled = true }
            }
            say("Wi-Fi is OFF — turn on TV Wi-Fi")
            return
        }

        if (ssid.isEmpty()) {
            if (Build.VERSION.SDK_INT < 29) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastConnectAttemptMs >= CONNECT_RETRY_MS) {
                    lastConnectAttemptMs = now
                    @Suppress("DEPRECATION")
                    runCatching { wifi.reconnect() }
                }
            }
            say("Disconnected — enter hotspot name & Save & Start")
            return
        }

        val match = findScanMatch(ssid)
        val now = SystemClock.elapsedRealtime()

        if (match != null) {
            say("Hotspot \"$ssid\" found (${match.level} dBm) — connecting...")
            if (Build.VERSION.SDK_INT < 29 && now - lastConnectAttemptMs >= CONNECT_RETRY_MS) {
                lastConnectAttemptMs = now
                val netId = ensureLegacyWifiConfig(ssid, pass)
                @Suppress("DEPRECATION")
                if (netId != -1) wifi.enableNetwork(netId, true)
                @Suppress("DEPRECATION")
                wifi.reconnect()
            }
        } else {
            val hint = when {
                configNote != null -> configNote
                !hasLocationPermission() -> "Grant Location for faster scan"
                else -> null
            }
            val base = "Waiting for \"$ssid\"... (turn on hotspot)"
            say(if (hint != null) "$base — $hint" else base)
        }
    }

    @Suppress("DEPRECATION")
    private fun findScanMatch(targetSsid: String): ScanResult? {
        if (!hasLocationPermission()) return null
        val results = try {
            wifi.scanResults
        } catch (_: SecurityException) {
            return null
        } catch (_: Exception) {
            return null
        }
        return results
            .filter { it.SSID == targetSsid }
            .maxByOrNull { it.level }
    }

    private fun say(text: String) {
        prefs.edit().putString("status", text).apply()
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(1, notif(text))
        }
    }

    @Suppress("DEPRECATION")
    private fun notif(text: String): Notification {
        val piFlags = if (Build.VERSION.SDK_INT >= 23) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val wifiPi = PendingIntent.getActivity(
            this,
            0,
            WifiShortcutService.buildWifiSettingsIntent(this),
            piFlags
        )
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH) else Notification.Builder(this)
        return b.setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Wi-Fi Keeper")
            .setContentText(text)
            .setContentIntent(wifiPi)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        started = false
        exec?.shutdownNow()
        exec = null
        if (receiverRegistered) {
            runCatching { unregisterReceiver(wifiReceiver) }
            receiverRegistered = false
        }
        if (callbackRegistered) {
            runCatching { cm.unregisterNetworkCallback(callback) }
            callbackRegistered = false
        }
        releaseWifiLock()
        wifiLock = null
        cpuLock?.let { if (it.isHeld) it.release() }
        cpuLock = null
        prefs.edit().putString("status", "Stopped").apply()
        super.onDestroy()
    }

    companion object {
        const val CH = "wifikeeper"
        const val ACTION_APPLY_CONFIG = "com.example.wifikeeper.APPLY_CONFIG"
        private const val KEEP_ALIVE_SEC = 10L
        private const val SCAN_WINDOW_MS = 125_000L
        private const val SCAN_GAP_MS = 31_000L
        private const val MAX_SCANS_IN_WINDOW = 4
        private const val CONNECT_RETRY_MS = 10_000L

        // Standard 29-byte DNS A-query for gstatic.com.
        private val DNS_QUERY_GSTATIC = byteArrayOf(
            0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x07, 'g'.code.toByte(), 's'.code.toByte(), 't'.code.toByte(), 'a'.code.toByte(),
            't'.code.toByte(), 'i'.code.toByte(), 'c'.code.toByte(),
            0x03, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0x00, 0x00, 0x01, 0x00, 0x01
        )
    }
}
