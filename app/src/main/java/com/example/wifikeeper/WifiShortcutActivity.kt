package com.example.wifikeeper

import android.app.Activity
import android.os.Bundle

/**
 * Invisible activity that opens the TV's Wi-Fi settings and closes. It shows up as its own tile on
 * the TV home screen, and a remote-remapping app can point a button at it
 * (action com.example.wifikeeper.OPEN_WIFI). No accessibility permission is needed.
 */
class WifiShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EventLog.init(applicationContext)
        val ok = TvIntents.launchFirstResolvable(this, TvIntents.buildWifiSettingsIntents(this, newTask = false))
        EventLog.add(if (ok) "Wi-Fi shortcut: opened TV Wi-Fi settings" else "Wi-Fi shortcut: no settings screen found")
        finish()
    }
}
