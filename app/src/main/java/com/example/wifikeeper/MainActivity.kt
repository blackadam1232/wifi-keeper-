package com.example.wifikeeper

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var prefs: SharedPreferences
    private lateinit var status: TextView

    // Kept as a field: SharedPreferences holds listeners weakly.
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
        if (key == "status") runOnUiThread { status.text = p.getString("status", "") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("wk", MODE_PRIVATE)
        status = findViewById(R.id.status)
        val ssid = findViewById<EditText>(R.id.ssid)
        val pass = findViewById<EditText>(R.id.pass)
        ssid.setText(prefs.getString("ssid", ""))
        pass.setText(prefs.getString("pass", ""))

        findViewById<Button>(R.id.start).setOnClickListener {
            prefs.edit()
                .putString("ssid", ssid.text.toString().trim())
                .putString("pass", pass.text.toString())
                .putBoolean("enabled", true)
                .apply()
            val i = Intent(this, KeepAliveService::class.java)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        }
        findViewById<Button>(R.id.stop).setOnClickListener {
            prefs.edit().putBoolean("enabled", false).apply()
            stopService(Intent(this, KeepAliveService::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        status.text = prefs.getString("status", "Not running")
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    override fun onPause() {
        super.onPause()
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }
}
