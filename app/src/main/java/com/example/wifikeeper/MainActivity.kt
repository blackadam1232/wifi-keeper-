package com.example.wifikeeper

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var prefs: SharedPreferences
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var ssidInput: EditText
    private lateinit var passInput: EditText
    private lateinit var wpa3Check: CheckBox
    private lateinit var lockAlwaysCheck: CheckBox
    private lateinit var suggestCheck: CheckBox
    private lateinit var batteryBtn: Button
    private lateinit var probeBtn: Button
    private lateinit var lockBtn: Button

    // Kept as a field: SharedPreferences holds listeners weakly.
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
        if (key == Prefs.STATUS) runOnUiThread { status.text = p.getString(Prefs.STATUS, "") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        EventLog.init(applicationContext)
        prefs = Prefs.of(this)

        status = findViewById(R.id.status)
        logView = findViewById(R.id.log)
        ssidInput = findViewById(R.id.ssid)
        passInput = findViewById(R.id.pass)
        wpa3Check = findViewById(R.id.wpa3)
        lockAlwaysCheck = findViewById(R.id.lock_always)
        suggestCheck = findViewById(R.id.use_suggestion)
        batteryBtn = findViewById(R.id.battery_opt)
        probeBtn = findViewById(R.id.probe_interval)
        lockBtn = findViewById(R.id.lock_mode)

        val version = runCatching {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull()
        if (!version.isNullOrEmpty()) {
            findViewById<TextView>(R.id.title).text = "Wi-Fi Keeper v$version"
        }

        ssidInput.setText(prefs.getString(Prefs.SSID, ""))
        passInput.setText(prefs.getString(Prefs.PASS, ""))
        wpa3Check.isChecked = prefs.getBoolean(Prefs.WPA3, false)
        lockAlwaysCheck.isChecked = prefs.getBoolean(Prefs.LOCK_ALWAYS, false)
        suggestCheck.isChecked = prefs.getBoolean(Prefs.USE_SUGGESTION, true)
        updateProbeButton()
        updateLockButton()

        findViewById<Button>(R.id.start).setOnClickListener {
            saveInputs(enabled = true)
            sendToService(KeepAliveService.ACTION_APPLY_CONFIG)
            requestNeededPermissions()
        }

        findViewById<Button>(R.id.stop).setOnClickListener {
            prefs.edit().putBoolean(Prefs.ENABLED, false).apply()
            stopService(Intent(this, KeepAliveService::class.java))
            Watchdog.cancel(this)
            EventLog.add("Stopped by the user")
        }

        findViewById<Button>(R.id.open_wifi).setOnClickListener {
            if (!TvIntents.launchFirstResolvable(this, TvIntents.buildWifiSettingsIntents(this, newTask = false))) {
                status.text = "Open TV Settings -> Network & Internet"
            }
        }

        findViewById<Button>(R.id.reconnect_now).setOnClickListener {
            if (needsRunningService()) return@setOnClickListener
            saveInputs(enabled = true)
            sendToService(KeepAliveService.ACTION_RECONNECT_NOW)
        }

        findViewById<Button>(R.id.scan_now).setOnClickListener {
            if (needsRunningService()) return@setOnClickListener
            sendToService(KeepAliveService.ACTION_SCAN_NOW)
        }

        findViewById<Button>(R.id.save_tv).setOnClickListener {
            saveInputs(enabled = prefs.getBoolean(Prefs.ENABLED, false))
            saveHotspotToTvWifi()
        }

        batteryBtn.setOnClickListener { requestBatteryExemption() }

        probeBtn.setOnClickListener {
            val choices = Prefs.PROBE_CHOICES
            val next = choices[(choices.indexOf(Prefs.probeSeconds(prefs)) + 1) % choices.size]
            prefs.edit().putInt(Prefs.PROBE_SEC, next).apply()
            updateProbeButton()
            applyIfRunning()
        }

        lockBtn.setOnClickListener {
            val next = (prefs.getInt(Prefs.LOCK_MODE, Prefs.LOCK_HIGH_PERF) + 1) % Prefs.LOCK_LABELS.size
            prefs.edit().putInt(Prefs.LOCK_MODE, next).apply()
            updateLockButton()
            applyIfRunning()
        }

        lockAlwaysCheck.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(Prefs.LOCK_ALWAYS, checked).apply()
            applyIfRunning()
        }

        suggestCheck.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(Prefs.USE_SUGGESTION, checked).apply()
            applyIfRunning()
        }

        findViewById<Button>(R.id.share_log).setOnClickListener { shareLog() }
        findViewById<Button>(R.id.save_log).setOnClickListener {
            val f = EventLog.exportToFile(this)
            status.text = if (f != null) "Log saved to ${f.absolutePath}" else "Could not save the log file"
        }
        findViewById<Button>(R.id.clear_log).setOnClickListener { EventLog.clear() }

        EventLog.add("App opened")
    }

    private fun needsRunningService(): Boolean {
        if (prefs.getBoolean(Prefs.ENABLED, false)) return false
        status.text = "Select Save & Start first"
        return true
    }

    private fun saveInputs(enabled: Boolean) {
        prefs.edit()
            .putString(Prefs.SSID, ssidInput.text.toString().trim())
            .putString(Prefs.PASS, passInput.text.toString())
            .putBoolean(Prefs.WPA3, wpa3Check.isChecked)
            .putBoolean(Prefs.LOCK_ALWAYS, lockAlwaysCheck.isChecked)
            .putBoolean(Prefs.USE_SUGGESTION, suggestCheck.isChecked)
            .putBoolean(Prefs.ENABLED, enabled)
            .apply()
    }

    private fun updateProbeButton() {
        probeBtn.text = "Check every ${Prefs.probeSeconds(prefs)} s"
    }

    private fun updateLockButton() {
        val mode = prefs.getInt(Prefs.LOCK_MODE, Prefs.LOCK_HIGH_PERF)
        lockBtn.text = "Wi-Fi lock: ${Prefs.LOCK_LABELS.getOrElse(mode) { "?" }}"
    }

    private fun applyIfRunning() {
        if (prefs.getBoolean(Prefs.ENABLED, false)) sendToService(KeepAliveService.ACTION_APPLY_CONFIG)
    }

    /** Starts the service (or delivers an action to the running one). */
    private fun sendToService(action: String?) {
        val i = Intent(this, KeepAliveService::class.java)
        if (action != null) i.action = action
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        } catch (e: Exception) {
            EventLog.add("Could not start the service: ${e.javaClass.simpleName}: ${e.message}")
            status.text = "Could not start the service (see the log)"
        }
    }

    private fun renderLog() {
        val lines = EventLog.recent(60).asReversed()
        logView.text = if (lines.isEmpty()) "(no events yet)" else lines.joinToString("\n")
    }

    private fun shareLog() {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Wi-Fi Keeper log")
            putExtra(Intent.EXTRA_TEXT, EventLog.exportText(this@MainActivity))
        }
        val ok = runCatching { startActivity(Intent.createChooser(send, "Share log")) }.isSuccess
        if (!ok) {
            val f = EventLog.exportToFile(this)
            status.text = "No app to share with. Log saved to ${f?.absolutePath ?: "(failed)"}"
        }
    }

    private fun requestNeededPermissions() {
        if (Build.VERSION.SDK_INT < 23) return
        val missing = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            missing += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missing += Manifest.permission.POST_NOTIFICATIONS
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_PERMS)
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        if (Build.VERSION.SDK_INT < 23) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            status.text = "Always Run is already enabled"
            return
        }
        val candidates = listOf(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            },
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            TvIntents.tvSettingsIntent("${TvIntents.TV_SETTINGS_PKG}.MainSettings", newTask = false)
        )
        if (!TvIntents.launchFirstResolvable(this, candidates)) {
            status.text = "Open TV Settings -> Apps -> Special app access -> Energy optimization -> Wi-Fi Keeper"
        }
    }

    private fun updateBatteryButton() {
        if (Build.VERSION.SDK_INT < 23) {
            batteryBtn.visibility = View.GONE
            return
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        batteryBtn.text = if (pm.isIgnoringBatteryOptimizations(packageName)) {
            "Always Run: ON"
        } else {
            "Allow Always Run"
        }
    }

    private fun saveHotspotToTvWifi() {
        val ssid = ssidInput.text.toString().trim()
        val pass = passInput.text.toString()
        val wpa3 = wpa3Check.isChecked

        if (ssid.isEmpty()) {
            status.text = "Enter your hotspot name (SSID) first"
            return
        }

        if (Build.VERSION.SDK_INT >= 30) {
            val builder = WifiNetworkSuggestion.Builder().setSsid(ssid)
            if (pass.isNotEmpty()) {
                if (wpa3) builder.setWpa3Passphrase(pass) else builder.setWpa2Passphrase(pass)
            }
            val addIntent = Intent(Settings.ACTION_WIFI_ADD_NETWORKS).apply {
                putParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST, arrayListOf(builder.build()))
            }
            if (addIntent.resolveActivity(packageManager) != null) {
                val started = runCatching {
                    @Suppress("DEPRECATION")
                    startActivityForResult(addIntent, REQ_ADD_WIFI)
                }.isSuccess
                if (started) return
            }
        }
        if (!TvIntents.launchFirstResolvable(this, TvIntents.buildWifiSettingsIntents(this, newTask = false))) {
            status.text = "Open TV Settings -> Network & Internet to save \"$ssid\""
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS && prefs.getBoolean(Prefs.ENABLED, false)) {
            sendToService(KeepAliveService.ACTION_APPLY_CONFIG)
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_ADD_WIFI) {
            if (resultCode == RESULT_OK) {
                status.text = "Hotspot saved to TV Wi-Fi Settings"
                EventLog.add("Hotspot saved to TV Wi-Fi settings")
                if (prefs.getBoolean(Prefs.ENABLED, false)) sendToService(KeepAliveService.ACTION_APPLY_CONFIG)
            } else {
                status.text = "TV Wi-Fi save cancelled"
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateBatteryButton()
        status.text = prefs.getString(Prefs.STATUS, "Not running")
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        EventLog.onChange = { runOnUiThread { renderLog() } }
        renderLog()
        if (prefs.getBoolean(Prefs.ENABLED, false)) sendToService(null)
    }

    override fun onPause() {
        super.onPause()
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
        EventLog.onChange = null
    }

    companion object {
        private const val REQ_PERMS = 101
        private const val REQ_ADD_WIFI = 102
    }
}
