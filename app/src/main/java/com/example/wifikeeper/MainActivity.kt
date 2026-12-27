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
    private lateinit var ssidInput: EditText
    private lateinit var passInput: EditText
    private lateinit var wpa3Check: CheckBox
    private lateinit var batteryBtn: Button

    // Kept as a field: SharedPreferences holds listeners weakly.
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
        if (key == "status") runOnUiThread { status.text = p.getString("status", "") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("wk", MODE_PRIVATE)
        status = findViewById(R.id.status)
        ssidInput = findViewById(R.id.ssid)
        passInput = findViewById(R.id.pass)
        wpa3Check = findViewById(R.id.wpa3)
        batteryBtn = findViewById(R.id.battery_opt)

        val version = runCatching {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull()
        if (!version.isNullOrEmpty()) {
            findViewById<TextView>(R.id.title).text = "Wi-Fi Keeper v$version"
        }

        ssidInput.setText(prefs.getString("ssid", ""))
        passInput.setText(prefs.getString("pass", ""))
        wpa3Check.isChecked = prefs.getBoolean("wpa3", false)

        findViewById<Button>(R.id.start).setOnClickListener {
            saveInputs(enabled = true)
            startKeepAlive(applyConfig = true)
            requestNeededPermissions()
        }

        findViewById<Button>(R.id.save_tv).setOnClickListener {
            saveInputs(enabled = prefs.getBoolean("enabled", false))
            saveHotspotToTvWifi()
        }

        findViewById<Button>(R.id.open_wifi).setOnClickListener {
            if (!TvIntents.launchFirstResolvable(this, TvIntents.buildWifiSettingsIntents(this, newTask = false))) {
                status.text = "Open TV Settings -> Network & Internet"
            }
        }

        batteryBtn.setOnClickListener { requestBatteryExemption() }

        findViewById<Button>(R.id.stop).setOnClickListener {
            prefs.edit().putBoolean("enabled", false).apply()
            stopService(Intent(this, KeepAliveService::class.java))
        }
    }

    private fun saveInputs(enabled: Boolean) {
        prefs.edit()
            .putString("ssid", ssidInput.text.toString().trim())
            .putString("pass", passInput.text.toString())
            .putBoolean("wpa3", wpa3Check.isChecked)
            .putBoolean("enabled", enabled)
            .apply()
    }

    private fun startKeepAlive(applyConfig: Boolean) {
        val i = Intent(this, KeepAliveService::class.java).apply {
            if (applyConfig) action = KeepAliveService.ACTION_APPLY_CONFIG
        }
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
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
                runCatching {
                    @Suppress("DEPRECATION")
                    startActivityForResult(addIntent, REQ_ADD_WIFI)
                    return
                }
            }
        }
        if (!TvIntents.launchFirstResolvable(this, TvIntents.buildWifiSettingsIntents(this, newTask = false))) {
            status.text = "Open TV Settings -> Network & Internet to save \"$ssid\""
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS && prefs.getBoolean("enabled", false)) {
            startKeepAlive(applyConfig = true)
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_ADD_WIFI) {
            if (resultCode == RESULT_OK) {
                status.text = "Hotspot saved to TV Wi-Fi Settings"
                if (prefs.getBoolean("enabled", false)) startKeepAlive(applyConfig = true)
            } else {
                status.text = "TV Wi-Fi save canceled"
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateBatteryButton()
        status.text = prefs.getString("status", "Not running")
        prefs.registerOnSharedPreferenceChangeListener(listener)
        if (prefs.getBoolean("enabled", false)) {
            startKeepAlive(applyConfig = false)
        }
    }

    override fun onPause() {
        super.onPause()
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    companion object {
        private const val REQ_PERMS = 101
        private const val REQ_ADD_WIFI = 102
    }
}
