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
import android.net.LinkProperties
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
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Foreground service that keeps the TV on the hotspot.
 *
 * Everything below runs on one worker thread ([exec]); Android callbacks only hand work to it via [post].
 */
class KeepAliveService : Service() {

    private data class Config(
        val ssid: String,
        val pass: String,
        val wpa3: Boolean,
        val useSuggestion: Boolean
    )

    private data class WifiStatus(
        val connected: Boolean,
        val ssid: String?,
        val ssidUnknown: Boolean,
        val speedMbps: Int,
        val rssi: Int,
        val freqMhz: Int
    )

    private lateinit var wifi: WifiManager
    private lateinit var cm: ConnectivityManager
    private var wifiLock: WifiManager.WifiLock? = null
    private var cpuLock: PowerManager.WakeLock? = null
    private var exec: ScheduledExecutorService? = null
    private val prefs by lazy { Prefs.of(this) }

    /** Legacy Wi-Fi calls (addNetwork, reconnect, setWifiEnabled) only work below Android 10 or for apps targeting 28 or lower. */
    private val legacyWifi: Boolean by lazy {
        Build.VERSION.SDK_INT < 29 || applicationInfo.targetSdkVersion < 29
    }

    private var started = false
    private var callbackRegistered = false
    private var receiverRegistered = false

    private var wifiNetwork: Network? = null
    private var callbackWifiInfo: WifiInfo? = null
    private var gateway: InetAddress? = null
    private var gatewayEverOk = false
    private var linkFailures = 0
    private var netDownCount = 0
    private var lastHealth: String? = null
    private var lastValidated: Boolean? = null
    private var lastOkLogMs = 0L
    private var lastSaid: String? = null

    private var lastConfigKey: String? = null
    private var configNote: String? = null
    private var disconnectedSinceMs = 0L
    private var lastConnectAttemptMs = 0L
    private var lastNudgeMs = 0L
    private var lastRecoveryMs = 0L
    private val scanTimestamps = ArrayDeque<Long>()

    // ---------------------------------------------------------------- Android callbacks

    private val netCallback: ConnectivityManager.NetworkCallback =
        if (Build.VERSION.SDK_INT >= 31) {
            object : ConnectivityManager.NetworkCallback(
                ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO
            ) {
                override fun onAvailable(network: Network) = onNetAvailable(network)
                override fun onLosing(network: Network, maxMsToLive: Int) = onNetLosing(maxMsToLive)
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                    onNetCaps(network, caps)
                override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) =
                    onNetLinkProps(network, lp)
                override fun onLost(network: Network) = onNetLost(network)
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = onNetAvailable(network)
                override fun onLosing(network: Network, maxMsToLive: Int) = onNetLosing(maxMsToLive)
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                    onNetCaps(network, caps)
                override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) =
                    onNetLinkProps(network, lp)
                override fun onLost(network: Network) = onNetLost(network)
            }
        }

    private val wifiReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiManager.SCAN_RESULTS_AVAILABLE_ACTION -> post { onScanResultsAvailable() }
                WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)
                    if (state == WifiManager.WIFI_STATE_ENABLED) {
                        post {
                            EventLog.add("Wi-Fi radio turned on")
                            applyConfigAndWatch(forceScan = true)
                        }
                    } else if (state == WifiManager.WIFI_STATE_DISABLED) {
                        post {
                            releaseWifiLockUnlessAlways()
                            say("Wi-Fi turned off")
                            EventLog.add("Wi-Fi radio turned off")
                            if (Build.VERSION.SDK_INT < 29) {
                                runCatching { wifi.isWifiEnabled = true }
                            }
                        }
                    }
                }
                WifiManager.SUPPLICANT_STATE_CHANGED_ACTION -> {
                    val s = intent.getParcelableExtra<SupplicantState>(WifiManager.EXTRA_NEW_STATE)
                    val err = intent.getIntExtra(WifiManager.EXTRA_SUPPLICANT_ERROR, 0)
                    EventLog.add("Supplicant: $s" + if (err != 0) " (error $err, 1 = wrong password)" else "")
                }
                WifiManager.NETWORK_STATE_CHANGED_ACTION -> {
                    val ni = intent.getParcelableExtra<android.net.NetworkInfo>(WifiManager.EXTRA_NETWORK_INFO)
                    EventLog.add("Wi-Fi state: ${ni?.detailedState}")
                    post { applyConfigAndWatch(forceScan = false) }
                }
                Intent.ACTION_SCREEN_ON -> {
                    EventLog.add("TV screen on")
                    post { applyConfigAndWatch(forceScan = true) }
                }
                Intent.ACTION_SCREEN_OFF -> EventLog.add("TV screen off")
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    val idle = Build.VERSION.SDK_INT >= 23 &&
                        (getSystemService(Context.POWER_SERVICE) as PowerManager).isDeviceIdleMode
                    EventLog.add("Doze (deep idle) mode: ${if (idle) "ON" else "off"}")
                }
            }
        }
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        EventLog.init(applicationContext)
        wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (Build.VERSION.SDK_INT >= 26) {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(
                    NotificationChannel(CH, "Wi-Fi Keeper", NotificationManager.IMPORTANCE_LOW)
                )
        }
        val hb = prefs.getLong(Prefs.HEARTBEAT, 0L)
        if (hb > 0L && prefs.getBoolean(Prefs.ENABLED, false)) {
            val gap = (System.currentTimeMillis() - hb) / 1000
            if (gap > 60) {
                EventLog.add("Service had been silent for ${gap}s (process killed, TV asleep or powered off)")
            }
        }
        EventLog.add(EventLog.deviceSummary(this))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val n = notif(lastSaid ?: "Starting...")
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(1, n)
            }
        } catch (e: Throwable) {
            EventLog.add("startForeground failed: ${e.javaClass.simpleName}: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent == null) EventLog.add("Android restarted the service after killing the process")

        if (!started) {
            start()
        } else {
            when (intent?.action) {
                ACTION_APPLY_CONFIG -> post {
                    rebuildWifiLock()
                    applyConfigAndWatch(forceScan = true)
                }
                ACTION_RECONNECT_NOW -> post { reconnectNow() }
                ACTION_SCAN_NOW -> post { scanNow() }
            }
        }
        return START_STICKY
    }

    @Suppress("DEPRECATION")
    private fun start() {
        started = true
        EventLog.add("Service started (probe every ${Prefs.probeSeconds(prefs)}s, legacy Wi-Fi API: $legacyWifi)")
        cpuLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wk:cpu")
            .apply { setReferenceCounted(false); acquire() }

        rebuildWifiLock()

        cm.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            netCallback
        )
        callbackRegistered = true

        val filter = IntentFilter().apply {
            addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
            addAction(WifiManager.SUPPLICANT_STATE_CHANGED_ACTION)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= 23) addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(wifiReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(wifiReceiver, filter)
        }
        receiverRegistered = true

        Watchdog.arm(this)

        val e = Executors.newSingleThreadScheduledExecutor()
        exec = e
        post { applyConfigAndWatch(forceScan = true) }
        try {
            e.schedule(Runnable { loop() }, 3, TimeUnit.SECONDS)
        } catch (ex: RejectedExecutionException) {
            // shutting down
        }
    }

    /** Periodic health check. Reschedules itself, so a changed probe interval applies on the next cycle. */
    private fun loop() {
        try {
            tick()
        } catch (t: Throwable) {
            EventLog.add("Check failed: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            try {
                exec?.schedule(Runnable { loop() }, Prefs.probeSeconds(prefs).toLong(), TimeUnit.SECONDS)
            } catch (ex: RejectedExecutionException) {
                // shutting down
            }
        }
    }

    private fun post(block: () -> Unit) {
        try {
            exec?.execute {
                try {
                    block()
                } catch (t: Throwable) {
                    EventLog.add("Task failed: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        } catch (ex: RejectedExecutionException) {
            // shutting down
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) EventLog.add("Android is low on memory (trim level $level)")
    }

    override fun onDestroy() {
        EventLog.add("Service stopped")
        started = false
        exec?.shutdownNow()
        exec = null
        if (receiverRegistered) {
            runCatching { unregisterReceiver(wifiReceiver) }
            receiverRegistered = false
        }
        if (callbackRegistered) {
            runCatching { cm.unregisterNetworkCallback(netCallback) }
            callbackRegistered = false
        }
        releaseWifiLockNow()
        cpuLock?.let { if (it.isHeld) it.release() }
        cpuLock = null
        if (!prefs.getBoolean(Prefs.ENABLED, false)) Watchdog.cancel(this)
        prefs.edit().putString(Prefs.STATUS, "Stopped").apply()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- network events

    private fun onNetAvailable(network: Network) = post {
        wifiNetwork = network
        linkFailures = 0
        gatewayEverOk = false
        disconnectedSinceMs = 0L
        EventLog.add("Wi-Fi network available")
        acquireWifiLockIfWanted()
        tick()
    }

    private fun onNetLosing(maxMsToLive: Int) {
        EventLog.add("Wi-Fi network is about to go (${maxMsToLive} ms left)")
    }

    private fun onNetCaps(network: Network, caps: NetworkCapabilities) {
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return
        val info = if (Build.VERSION.SDK_INT >= 29) caps.transportInfo as? WifiInfo else null
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        post {
            wifiNetwork = network
            if (info != null) callbackWifiInfo = info
            if (validated != lastValidated) {
                lastValidated = validated
                EventLog.add("Android says internet is ${if (validated) "validated" else "NOT validated"}")
            }
        }
    }

    private fun onNetLinkProps(network: Network, lp: LinkProperties) = post {
        if (wifiNetwork == null || wifiNetwork == network) {
            val gw = defaultGateway(lp)
            if (gw?.hostAddress != gateway?.hostAddress) {
                gateway = gw
                gatewayEverOk = false
                val dns = lp.dnsServers.joinToString(", ") { it.hostAddress ?: "?" }
                EventLog.add("Hotspot gateway ${gw?.hostAddress ?: "unknown"}, DNS $dns")
            }
        }
    }

    private fun onNetLost(network: Network) = post {
        // Ignore the teardown of an old network if another Wi-Fi network is already active.
        val active = findActiveWifiNetwork()
        if (active != null && active != network) {
            wifiNetwork = active
            return@post
        }
        if (wifiNetwork == network || active == null) {
            wifiNetwork = null
            callbackWifiInfo = null
        }
        linkFailures = 0
        gatewayEverOk = false
        lastValidated = null
        disconnectedSinceMs = SystemClock.elapsedRealtime()
        releaseWifiLockUnlessAlways()
        say("Wi-Fi lost, watching for the hotspot...")
        EventLog.add("Wi-Fi network lost")
        applyConfigAndWatch(forceScan = true)
    }

    private fun defaultGateway(lp: LinkProperties): InetAddress? =
        lp.routes.firstOrNull { it.isDefaultRoute && it.hasGateway() && it.gateway is Inet4Address }?.gateway

    // ---------------------------------------------------------------- main logic

    private fun applyConfigAndWatch(forceScan: Boolean) {
        val cfg = readConfig()
        ensureNetworkConfigured(cfg, force = false)
        val st = currentWifiStatus()
        if (!st.connected || isWrongSsid(cfg.ssid, st)) {
            releaseWifiLockUnlessAlways()
            maybeStartScan(forceScan)
            handleDisconnected(cfg, st)
        } else {
            acquireWifiLockIfWanted()
            tick()
        }
        if (prefs.getBoolean(Prefs.LOCK_ALWAYS, false)) acquireWifiLockIfWanted()
    }

    private fun onScanResultsAvailable() {
        val cfg = readConfig()
        val st = currentWifiStatus()
        if (!st.connected || isWrongSsid(cfg.ssid, st)) handleDisconnected(cfg, st)
    }

    private fun tick() {
        prefs.edit().putLong(Prefs.HEARTBEAT, System.currentTimeMillis()).apply()
        val cfg = readConfig()
        ensureNetworkConfigured(cfg, force = false)
        val st = currentWifiStatus()

        if (!st.connected || isWrongSsid(cfg.ssid, st)) {
            handleDisconnected(cfg, st)
            return
        }
        disconnectedSinceMs = 0L
        acquireWifiLockIfWanted()

        val net = wifiNetwork
        val gwMs = probeGatewayMs(net)
        if (gwMs >= 0) gatewayEverOk = true
        val netMs = if (gateway != null && gwMs < 0 && gatewayEverOk) -1L else probeInternetMs(net)
        val label = st.ssid ?: cfg.ssid.ifEmpty { "Wi-Fi" }

        when {
            netMs >= 0 -> {
                linkFailures = 0
                netDownCount = 0
                val text = formatOnlineStatus(st, gwMs, netMs)
                say(text)
                val now = SystemClock.elapsedRealtime()
                if (lastHealth != "online" || now - lastOkLogMs > 600_000L) {
                    lastOkLogMs = now
                    EventLog.add(text)
                }
                lastHealth = "online"
            }
            gwMs >= 0 -> {
                // The phone answers, the internet does not: mobile data is probably paused. Do not touch Wi-Fi.
                linkFailures = 0
                netDownCount++
                setHealth("phone-no-data", "Hotspot OK ($label) but the phone has no internet (mobile data?) [$netDownCount]")
            }
            gateway != null && gatewayEverOk -> {
                linkFailures++
                setHealth("link-down", "Hotspot ($label) is not answering ($linkFailures/$LINK_FAIL_LIMIT)")
                if (linkFailures >= LINK_FAIL_LIMIT) recoverLink(cfg)
            }
            else -> {
                // No usable gateway evidence, so nothing here proves the link is broken.
                setHealth("unknown", "Wi-Fi connected ($label), no internet reply yet")
            }
        }
    }

    private fun setHealth(key: String, text: String) {
        say(text)
        if (key != lastHealth) {
            lastHealth = key
            EventLog.add(text)
        }
    }

    private fun formatOnlineStatus(status: WifiStatus, gwMs: Long, netMs: Long): String {
        val parts = mutableListOf("Online OK")
        if (status.speedMbps > 0) parts += "${status.speedMbps} Mbps"
        when {
            status.freqMhz in 2400..2500 -> parts += "2.4 GHz"
            status.freqMhz in 4900..5900 -> parts += "5 GHz"
        }
        if (status.rssi in -120..-1) parts += "${status.rssi} dBm"
        if (gwMs >= 0) parts += "phone ${gwMs}ms"
        parts += "net ${netMs}ms"
        parts += SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val base = parts.joinToString(" • ")
        return if (configNote != null) "$base ($configNote)" else base
    }

    private fun handleDisconnected(cfg: Config, st: WifiStatus) {
        val now = SystemClock.elapsedRealtime()
        if (disconnectedSinceMs == 0L) {
            disconnectedSinceMs = now
            EventLog.add(
                if (st.connected) "On \"${st.ssid}\" instead of \"${cfg.ssid}\"" else "Not connected to Wi-Fi"
            )
        }
        linkFailures = 0
        releaseWifiLockUnlessAlways()
        maybeStartScan(forceImmediate = false)
        checkVisibleHotspotAndConnect(cfg, st)
    }

    private fun checkVisibleHotspotAndConnect(cfg: Config, st: WifiStatus) {
        if (!wifi.isWifiEnabled) {
            if (Build.VERSION.SDK_INT < 29) {
                @Suppress("DEPRECATION")
                runCatching { wifi.isWifiEnabled = true }
            }
            setHealth("wifi-off", "Wi-Fi is OFF, turn on TV Wi-Fi")
            return
        }
        if (cfg.ssid.isEmpty()) {
            say("Disconnected, enter the hotspot name and select Save & Start")
            return
        }

        val match = findScanMatch(cfg.ssid)
        val now = SystemClock.elapsedRealtime()

        if (match != null) {
            val onOther = if (st.connected) "on \"${st.ssid}\", " else ""
            setHealth("visible", "Hotspot \"${cfg.ssid}\" found (${match.level} dBm), ${onOther}connecting...")
            if (legacyWifi) {
                if (now - lastConnectAttemptMs >= CONNECT_RETRY_MS) {
                    lastConnectAttemptMs = now
                    legacyConnect(cfg)
                }
            } else if (now - disconnectedSinceMs >= NUDGE_AFTER_MS && now - lastNudgeMs >= NUDGE_GAP_MS) {
                lastNudgeMs = now
                nudgeReconnect(cfg, "hotspot visible but Android has not joined it")
            }
        } else {
            val hint = when {
                configNote != null -> configNote
                !hasLocationPermission() -> "grant Location for faster scanning"
                else -> null
            }
            val base = "Waiting for \"${cfg.ssid}\" (turn on the hotspot)"
            setHealth("waiting", if (hint != null) "$base, $hint" else base)
        }
    }

    // ---------------------------------------------------------------- recovery actions

    private fun recoverLink(cfg: Config) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRecoveryMs < RECOVERY_GAP_MS) return
        lastRecoveryMs = now
        EventLog.add("Recovery: the phone has not answered for $linkFailures checks")
        nudgeReconnect(cfg, "hotspot silent")
    }

    /** Asks Android to look at the hotspot again. Never switches Wi-Fi off. */
    @Suppress("DEPRECATION")
    private fun nudgeReconnect(cfg: Config, why: String) {
        maybeStartScan(forceImmediate = true)
        if (legacyWifi) {
            val id = ensureLegacyWifiConfig(cfg.ssid, cfg.pass)
            val d = runCatching { wifi.disconnect() }.getOrDefault(false)
            val e = if (id != -1) runCatching { wifi.enableNetwork(id, true) }.getOrDefault(false) else false
            val r = runCatching { wifi.reconnect() }.getOrDefault(false)
            EventLog.add("Reconnect ($why): disconnect=$d enable=$e reconnect=$r netId=$id")
        } else if (Build.VERSION.SDK_INT >= 29 && cfg.ssid.isNotEmpty() && cfg.useSuggestion) {
            registerSuggestion(cfg, null)
            EventLog.add("Reconnect ($why): suggestion re-registered, Android decides when to join")
        } else {
            EventLog.add("Reconnect ($why): nothing to do on this setup")
        }
    }

    @Suppress("DEPRECATION")
    private fun legacyConnect(cfg: Config) {
        val id = ensureLegacyWifiConfig(cfg.ssid, cfg.pass)
        val e = if (id != -1) runCatching { wifi.enableNetwork(id, true) }.getOrDefault(false) else false
        val r = runCatching { wifi.reconnect() }.getOrDefault(false)
        EventLog.add("Connecting (legacy): netId=$id enable=$e reconnect=$r")
    }

    private fun reconnectNow() {
        val cfg = readConfig()
        EventLog.add("Reconnect now pressed")
        if (cfg.ssid.isEmpty()) {
            say("Enter the hotspot name first")
            return
        }
        ensureNetworkConfigured(cfg, force = true)
        lastNudgeMs = SystemClock.elapsedRealtime()
        nudgeReconnect(cfg, "button")
        say("Reconnect requested, watching...")
    }

    @Suppress("DEPRECATION")
    private fun scanNow() {
        val accepted = try {
            wifi.startScan()
        } catch (e: SecurityException) {
            EventLog.add("Scan blocked: ${e.message}")
            false
        }
        val found = runCatching { wifi.scanResults.size }.getOrDefault(-1)
        EventLog.add("Scan now: accepted=$accepted, ${if (found >= 0) "$found networks known" else "results unavailable"}")
        say(if (accepted) "Scanning..." else "Android refused the scan (limit reached, try again in a minute)")
    }

    // ---------------------------------------------------------------- configuration

    private fun readConfig() = Config(
        ssid = (prefs.getString(Prefs.SSID, "") ?: "").trim(),
        pass = prefs.getString(Prefs.PASS, "") ?: "",
        wpa3 = prefs.getBoolean(Prefs.WPA3, false),
        useSuggestion = prefs.getBoolean(Prefs.USE_SUGGESTION, true)
    )

    private fun isWrongSsid(targetSsid: String, status: WifiStatus): Boolean {
        if (targetSsid.isEmpty() || status.ssidUnknown || status.ssid.isNullOrEmpty()) return false
        return status.ssid != targetSsid
    }

    private fun ensureNetworkConfigured(cfg: Config, force: Boolean) {
        if (cfg.ssid.isEmpty()) {
            configNote = null
            return
        }
        val key = "${cfg.ssid}\u0000${cfg.pass}\u0000${cfg.wpa3}\u0000${cfg.useSuggestion}\u0000$legacyWifi"
        if (key == lastConfigKey && !force) return

        if (legacyWifi) {
            val id = ensureLegacyWifiConfig(cfg.ssid, cfg.pass)
            if (id != -1) lastConfigKey = key
        } else if (Build.VERSION.SDK_INT >= 29) {
            registerSuggestion(cfg, key)
        }
    }

    @TargetApi(29)
    private fun registerSuggestion(cfg: Config, key: String?) {
        // Always start from a clean slate so an old SSID or password cannot linger.
        val removed = runCatching { wifi.removeNetworkSuggestions(emptyList<WifiNetworkSuggestion>()) }.getOrNull()
        if (key != null) lastConfigKey = key

        if (!cfg.useSuggestion) {
            configNote = null
            EventLog.add("App suggestion is off; removed old ones (${removed?.let { suggestionStatusName(it) }}). Android uses the Wi-Fi saved in TV settings.")
            return
        }

        val builder = WifiNetworkSuggestion.Builder()
            .setSsid(cfg.ssid)
            .setPriority(100)
            .setIsAppInteractionRequired(false)
        if (cfg.pass.isNotEmpty()) {
            if (cfg.wpa3) builder.setWpa3Passphrase(cfg.pass) else builder.setWpa2Passphrase(cfg.pass)
        }
        val status = wifi.addNetworkSuggestions(listOf(builder.build()))
        EventLog.add("Suggestion for \"${cfg.ssid}\": ${suggestionStatusName(status)}")
        configNote = when (status) {
            WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS,
            WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_DUPLICATE -> null
            WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_APP_DISALLOWED -> "tap 'Save to TV Wi-Fi' once"
            else -> "suggestion error: ${suggestionStatusName(status)}"
        }
    }

    private fun suggestionStatusName(code: Int): String = when (code) {
        WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS -> "SUCCESS"
        WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_INTERNAL -> "ERROR_INTERNAL"
        WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_APP_DISALLOWED -> "ERROR_APP_DISALLOWED (not approved by the user)"
        WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_DUPLICATE -> "ADD_DUPLICATE (already present)"
        WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_EXCEEDS_MAX_PER_APP -> "ERROR_ADD_EXCEEDS_MAX_PER_APP"
        WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_REMOVE_INVALID -> "REMOVE_INVALID (none to remove)"
        WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_NOT_ALLOWED -> "ERROR_ADD_NOT_ALLOWED"
        WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_INVALID -> "ERROR_ADD_INVALID"
        else -> "code $code"
    }

    @Suppress("DEPRECATION")
    private fun ensureLegacyWifiConfig(ssid: String, pass: String): Int {
        if (ssid.isEmpty()) return -1
        return try {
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
                configNote = "could not save the Wi-Fi config"
            }
            netId
        } catch (e: Exception) {
            configNote = "Wi-Fi config error: ${e.javaClass.simpleName}"
            -1
        }
    }

    // ---------------------------------------------------------------- Wi-Fi lock

    @Suppress("DEPRECATION")
    private fun rebuildWifiLock() {
        releaseWifiLockNow()
        val mode = prefs.getInt(Prefs.LOCK_MODE, Prefs.LOCK_HIGH_PERF)
        val lock: WifiManager.WifiLock? = when {
            mode == Prefs.LOCK_OFF -> null
            mode == Prefs.LOCK_LOW_LATENCY && Build.VERSION.SDK_INT >= 29 ->
                wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "wk:ll")
            else -> wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "wk:hp")
        }
        lock?.setReferenceCounted(false)
        wifiLock = lock
        val always = prefs.getBoolean(Prefs.LOCK_ALWAYS, false)
        val name = Prefs.LOCK_LABELS.getOrElse(mode) { "?" }
        EventLog.add("Wi-Fi lock: $name, held ${if (always) "all the time" else "only while connected"}")
        if (always) acquireWifiLockIfWanted()
    }

    private fun acquireWifiLockIfWanted() {
        runCatching { wifiLock?.let { if (!it.isHeld) it.acquire() } }
    }

    private fun releaseWifiLockNow() {
        runCatching { wifiLock?.let { if (it.isHeld) it.release() } }
        wifiLock = null
    }

    private fun releaseWifiLockUnlessAlways() {
        if (prefs.getBoolean(Prefs.LOCK_ALWAYS, false)) return
        runCatching { wifiLock?.let { if (it.isHeld) it.release() } }
    }

    // ---------------------------------------------------------------- status and scanning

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
            if (wifi.startScan()) scanTimestamps.addLast(now)
        } catch (e: SecurityException) {
            // Android 11+ can refuse background scans; the passive scan receiver still works.
        }
    }

    @Suppress("DEPRECATION")
    private fun findScanMatch(targetSsid: String): ScanResult? {
        if (!hasLocationPermission()) return null
        val results = try {
            wifi.scanResults
        } catch (e: Exception) {
            return null
        }
        return results.filter { it.SSID == targetSsid }.maxByOrNull { it.level }
    }

    // ---------------------------------------------------------------- probes

    private fun elapsed(since: Long): Long = (SystemClock.elapsedRealtime() - since).coerceAtLeast(1L)

    /** Is the phone itself (the hotspot gateway) answering? Independent of the phone's mobile data. */
    private fun probeGatewayMs(net: Network?): Long {
        val gw = gateway ?: return -1L
        val t0 = SystemClock.elapsedRealtime()
        try {
            Socket().use { s ->
                net?.bindSocket(s)
                s.connect(InetSocketAddress(gw, 53), 1500)
            }
            return elapsed(t0)
        } catch (e: ConnectException) {
            // A refused connection still proves the phone answered.
            val m = e.message ?: ""
            if (m.contains("refused", ignoreCase = true) || m.contains("ECONNREFUSED")) return elapsed(t0)
        } catch (e: Exception) {
            // timeout or unreachable: try UDP below
        }
        return udpDnsMs(gw, net, 1500)
    }

    /** Is the wider internet reachable through the phone? Probes are bound to the Wi-Fi network. */
    private fun probeInternetMs(net: Network?): Long {
        for (dnsHost in listOf("1.1.1.1", "8.8.8.8")) {
            val ms = udpDnsMs(InetAddress.getByName(dnsHost), net, 2000)
            if (ms >= 0) return ms
        }
        // HTTPS fallback in case UDP 53 is blocked.
        val t0 = SystemClock.elapsedRealtime()
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://connectivitycheck.gstatic.com/generate_204")
            conn = ((net?.openConnection(url) ?: url.openConnection()) as HttpURLConnection).apply {
                connectTimeout = 2500
                readTimeout = 2500
                useCaches = false
                instanceFollowRedirects = false
                setRequestProperty("Connection", "close")
            }
            if (conn.responseCode in 200..299) elapsed(t0) else -1L
        } catch (e: Exception) {
            -1L
        } finally {
            conn?.disconnect()
        }
    }

    private fun udpDnsMs(host: InetAddress, net: Network?, timeoutMs: Int): Long {
        val t0 = SystemClock.elapsedRealtime()
        return try {
            DatagramSocket().use { sock ->
                if (net != null && Build.VERSION.SDK_INT >= 22) net.bindSocket(sock)
                sock.soTimeout = timeoutMs
                sock.send(DatagramPacket(DNS_QUERY_GSTATIC, DNS_QUERY_GSTATIC.size, host, 53))
                val buf = ByteArray(256)
                val resp = DatagramPacket(buf, buf.size)
                sock.receive(resp)
                if (resp.length >= 12) elapsed(t0) else -1L
            }
        } catch (e: Exception) {
            -1L
        }
    }

    // ---------------------------------------------------------------- notification

    private fun say(text: String) {
        if (text == lastSaid) return
        lastSaid = text
        prefs.edit().putString(Prefs.STATUS, text).apply()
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
        val wifiPi = PendingIntent.getActivity(this, 0, TvIntents.buildWifiSettingsIntent(this), piFlags)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH) else Notification.Builder(this)
        return b.setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Wi-Fi Keeper")
            .setContentText(text)
            .setContentIntent(wifiPi)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val CH = "wifikeeper"
        const val ACTION_APPLY_CONFIG = "com.example.wifikeeper.APPLY_CONFIG"
        const val ACTION_RECONNECT_NOW = "com.example.wifikeeper.RECONNECT_NOW"
        const val ACTION_SCAN_NOW = "com.example.wifikeeper.SCAN_NOW"

        private const val SCAN_WINDOW_MS = 125_000L
        private const val SCAN_GAP_MS = 31_000L
        private const val MAX_SCANS_IN_WINDOW = 4
        private const val CONNECT_RETRY_MS = 10_000L
        private const val NUDGE_AFTER_MS = 45_000L
        private const val NUDGE_GAP_MS = 180_000L
        private const val RECOVERY_GAP_MS = 60_000L
        private const val LINK_FAIL_LIMIT = 3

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
