package com.example.wifikeeper

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings

object TvIntents {
    const val TV_SETTINGS_PKG = "com.android.tv.settings"

    fun tvSettingsIntent(className: String, newTask: Boolean): Intent =
        Intent(Intent.ACTION_MAIN).apply {
            component = ComponentName(TV_SETTINGS_PKG, className)
            if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun buildWifiSettingsIntents(context: Context, newTask: Boolean): List<Intent> {
        val isTv = context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        val list = mutableListOf<Intent>()
        if (Build.VERSION.SDK_INT >= 29 && !isTv) {
            list += Intent(Settings.Panel.ACTION_WIFI).apply {
                if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        if (isTv) {
            list += tvSettingsIntent("$TV_SETTINGS_PKG.connectivity.NetworkActivity", newTask)
        }
        list += Intent(Settings.ACTION_WIFI_SETTINGS).apply {
            if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (isTv) {
            list += tvSettingsIntent("$TV_SETTINGS_PKG.MainSettings", newTask)
        }
        return list
    }

    fun buildWifiSettingsIntent(context: Context): Intent {
        val pm = context.packageManager
        val candidates = buildWifiSettingsIntents(context, newTask = true)
        return candidates.firstOrNull { it.resolveActivity(pm) != null }
            ?: Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun launchFirstResolvable(context: Context, intents: List<Intent>): Boolean {
        val pm = context.packageManager
        for (intent in intents) {
            if (intent.resolveActivity(pm) != null) {
                if (runCatching { context.startActivity(intent) }.isSuccess) {
                    return true
                }
            }
        }
        return false
    }
}
