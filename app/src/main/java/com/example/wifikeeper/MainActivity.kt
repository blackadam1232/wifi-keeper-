package com.example.wifikeeper

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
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
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityManager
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
    private lateinit var pickKeyBtn: Button
    private lateinit var shortcutBtn: Button

    private var capturingKey = false

    // Kept as a field: SharedPreferences holds listeners weakly.
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
        if (key == "status" && !capturingKey) {
            runOnUiThread { status.text = p.getString("status", "") }
        }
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
        pickKeyBtn = findViewById(R.id.pick_key)
        shortcutBtn = findViewById(R.id.enable_shortcut)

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
            setKeyCapture(false)
            saveInputs(enabled = true)
            startKeepAlive(applyConfig = true)
            requestNeededPermissions()
        }

        findViewById<Button>(R.id.save_tv).setOnClickListener {
            setKeyCapture(false)
            saveInputs(enabled = prefs.getBoolean("enabled", false))
            saveHotspotToTvWifi()
        }

        batteryBtn.setOnClickListener {
            setKeyCapture(false)
            requestBatteryExemption()
        }

        pickKeyBtn.setOnClickListener {
            setKeyCapture(!capturingKey)
        }

        shortcutBtn.setOnClickListener {
            setKeyCapture(false)
            openAccessibilitySettings()
        }

        findViewById<Button>(R.id.stop).setOnClickListener {
            setKeyCapture(false)
            prefs.edit().putBoolean("enabled", false).apply()
            stopService(Intent(this, KeepAliveService::class.java))
        }
    }

    private fun setKeyCapture(active: Boolean) {
        capturingKey = active
        WifiShortcutService.pauseForKeyCapture = active
        if (active) {
            pickKeyBtn.text = "Press remote key..."
            status.text = "Press any spare remote button (Info/Menu/Blue/Mute), OK to toggle 1x/2x, or Back to cancel"
        } else {
            updateShortcutButtons()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!capturingKey) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_UP) return true
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) return true

        when (val code = event.keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                setKeyCapture(false)
                status.text = prefs.getString("status", "Shortcut unchanged")
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER -> {
                val curDouble = prefs.getBoolean(WifiShortcutService.PREF_SHORTCUT_DOUBLE, true)
                prefs.edit().putBoolean(WifiShortcutService.PREF_SHORTCUT_DOUBLE, !curDouble).apply()
                setKeyCapture(false)
                status.text = "Remote shortcut updated: ${formatShortcutLabel()}"
                return true
            }
            else -> {
                if (WifiShortcutService.isBlockedSystemKey(code)) {
                    status.text = "Can't use D-Pad/Back/Home/Power — press Info, Menu, Color, Mute, etc."
                    return true
                }
                val preferDouble = code == KeyEvent.KEYCODE_VOLUME_MUTE ||
                    code == KeyEvent.KEYCODE_MUTE ||
                    code == KeyEvent.KEYCODE_VOLUME_UP ||
                    code == KeyEvent.KEYCODE_VOLUME_DOWN
                prefs.edit()
                    .putInt(WifiShortcutService.PREF_SHORTCUT_KEY, code)
                    .putBoolean(WifiShortcutService.PREF_SHORTCUT_DOUBLE, preferDouble)
                    .apply()
                setKeyCapture(false)
                status.text = "Saved shortcut: ${formatShortcutLabel()}"
                return true
            }
        }
    }

    private fun formatShortcutLabel(): String {
        val code = prefs.getInt(WifiShortcutService.PREF_SHORTCUT_KEY, WifiShortcutService.DEFAULT_SHORTCUT_KEY)
        val dbl = prefs.getBoolean(WifiShortcutService.PREF_SHORTCUT_DOUBLE, true)
        val name = KeyEvent.keyCodeToString(code)
            .removePrefix("KEYCODE_")
            .replace("VOLUME_MUTE", "MUTE")
        return "${if (dbl) "2x" else "1x"} $name"
    }

    private fun isShortcutEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val target = ComponentName(this, WifiShortcutService::class.java)
        return am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any { info ->
            val cn = ComponentName.unflattenFromString(info.id)
            cn == target || info.resolveInfo?.serviceInfo?.let {
                it.packageName == packageName && it.name == WifiShortcutService::class.java.name
            } == true
        }
    }

    private fun updateShortcutButtons() {
        pickKeyBtn.text = "Shortcut: ${formatShortcutLabel()}"
        shortcutBtn.text = if (isShortcutEnabled()) "Remote Shortcut: ON" else "Remote Shortcut: OFF"
    }

    private fun openAccessibilitySettings() {
        val tvPkg = "com.android.tv.settings"
        val isTv = packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        val candidates = buildList {
            if (isTv) {
                add(WifiShortcutService.tvSettingsIntent("$tvPkg.system.AccessibilityActivity", newTask = false))
            }
            add(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            if (isTv) {
                add(WifiShortcutService.tvSettingsIntent("$tvPkg.MainSettings", newTask = false))
            }
        }
        if (WifiShortcutService.launchFirstResolvable(this, candidates)) {
            status.text = "Turn on 'Wi-Fi Keeper Shortcut' in Accessibility (Android 13+: Apps -> Wi-Fi Keeper -> Allow restricted settings if blocked)"
        } else {
            status.text = "Open TV Settings -> System / Device Preferences -> Accessibility -> Wi-Fi Keeper Shortcut"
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
            WifiShortcutService.tvSettingsIntent("com.android.tv.settings.MainSettings", newTask = false)
        )
        if (!WifiShortcutService.launchFirstResolvable(this, candidates)) {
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
        if (!WifiShortcutService.launchFirstResolvable(this, WifiShortcutService.buildWifiSettingsIntents(this, newTask = false))) {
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
        updateShortcutButtons()
        if (!capturingKey) {
            status.text = prefs.getString("status", "Not running")
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        if (prefs.getBoolean("enabled", false)) {
            startKeepAlive(applyConfig = false)
        }
    }

    override fun onPause() {
        super.onPause()
        setKeyCapture(false)
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    companion object {
        private const val REQ_PERMS = 101
        private const val REQ_ADD_WIFI = 102
    }
}
