package com.example.wifikeeper

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

class WifiShortcutService : AccessibilityService() {

    private var lastTapMs = 0L
    private var lastTapKey = KeyEvent.KEYCODE_UNKNOWN
    private var consumedDownKey = KeyEvent.KEYCODE_UNKNOWN

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Key events only; no screen content inspection needed.
    }

    override fun onInterrupt() {
        lastTapMs = 0L
        consumedDownKey = KeyEvent.KEYCODE_UNKNOWN
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (pauseForKeyCapture) return false

        val prefs = getSharedPreferences("wk", MODE_PRIVATE)
        val targetKey = prefs.getInt(PREF_SHORTCUT_KEY, DEFAULT_SHORTCUT_KEY)
        val doublePress = prefs.getBoolean(PREF_SHORTCUT_DOUBLE, true)
        val keyCode = event.keyCode

        if (keyCode != targetKey || isBlockedSystemKey(keyCode)) {
            return false
        }

        if (event.action == KeyEvent.ACTION_UP) {
            if (consumedDownKey == keyCode) {
                consumedDownKey = KeyEvent.KEYCODE_UNKNOWN
                return true
            }
            return false
        }

        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) {
            return consumedDownKey == keyCode
        }

        if (!doublePress) {
            consumedDownKey = keyCode
            openWifiOverlay(this)
            return true
        }

        val now = SystemClock.elapsedRealtime()
        if (lastTapKey == keyCode && now - lastTapMs <= DOUBLE_TAP_WINDOW_MS) {
            lastTapMs = 0L
            lastTapKey = KeyEvent.KEYCODE_UNKNOWN
            consumedDownKey = keyCode
            openWifiOverlay(this)
            return true
        }

        lastTapKey = keyCode
        lastTapMs = now
        return false
    }

    companion object {
        const val PREF_SHORTCUT_KEY = "shortcut_key"
        const val PREF_SHORTCUT_DOUBLE = "shortcut_double"
        const val DEFAULT_SHORTCUT_KEY = KeyEvent.KEYCODE_VOLUME_MUTE
        private const val DOUBLE_TAP_WINDOW_MS = 450L

        @Volatile
        var pauseForKeyCapture = false

        fun isBlockedSystemKey(keyCode: Int): Boolean = when (keyCode) {
            KeyEvent.KEYCODE_UNKNOWN,
            KeyEvent.KEYCODE_HOME,
            KeyEvent.KEYCODE_POWER,
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT -> true
            else -> false
        }

        fun buildWifiSettingsIntent(context: Context): Intent {
            val pm = context.packageManager
            val isTv = pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
            if (Build.VERSION.SDK_INT >= 29 && !isTv) {
                val panelIntent = Intent(Settings.Panel.ACTION_WIFI).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (panelIntent.resolveActivity(pm) != null) return panelIntent
            }
            val wifiIntent = Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (wifiIntent.resolveActivity(pm) != null) return wifiIntent
            return Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        fun openWifiOverlay(context: Context) {
            runCatching { context.startActivity(buildWifiSettingsIntent(context)) }
        }
    }
}
