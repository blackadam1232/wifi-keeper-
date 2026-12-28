package com.example.wifikeeper

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Small timestamped event log. Kept in memory (last 300 lines) and mirrored to a file in the app's
 * private storage, so the history survives the process being killed.
 */
object EventLog {
    private const val MAX_LINES = 300
    private const val MAX_FILE_BYTES = 96 * 1024L

    private val lock = Any()
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
    private var file: File? = null

    @Volatile
    var onChange: (() -> Unit)? = null

    fun init(context: Context) {
        synchronized(lock) {
            if (file != null) return
            val f = File(context.applicationContext.filesDir, "events.log")
            file = f
            runCatching {
                if (f.exists()) f.readLines().takeLast(MAX_LINES).forEach { lines.addLast(it) }
            }
        }
    }

    fun add(message: String) {
        synchronized(lock) {
            val line = fmt.format(Date()) + "  " + message
            lines.addLast(line)
            while (lines.size > MAX_LINES) lines.removeFirst()
            file?.let { f ->
                runCatching {
                    if (f.length() > MAX_FILE_BYTES) {
                        f.writeText(lines.joinToString("\n") + "\n")
                    } else {
                        f.appendText(line + "\n")
                    }
                }
            }
        }
        onChange?.invoke()
    }

    fun recent(count: Int): List<String> = synchronized(lock) { lines.toList().takeLast(count) }

    fun clear() {
        synchronized(lock) {
            lines.clear()
            runCatching { file?.delete() }
        }
        onChange?.invoke()
    }

    @Suppress("DEPRECATION")
    fun deviceSummary(context: Context): String {
        val ctx = context.applicationContext
        val version = runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        }.getOrNull() ?: "?"
        val battery = if (Build.VERSION.SDK_INT >= 23) {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(ctx.packageName)) "exempt" else "optimised"
        } else {
            "n/a"
        }
        val tv = if (ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)) "TV" else "not a TV"
        return "Wi-Fi Keeper v$version | Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) | " +
            "${Build.MANUFACTURER} ${Build.MODEL} | targetSdk ${ctx.applicationInfo.targetSdkVersion} | " +
            "battery $battery | $tv"
    }

    fun exportText(context: Context): String =
        deviceSummary(context) + "\n----\n" + recent(MAX_LINES).joinToString("\n")

    /** Writes the log to the app's external files folder (or private storage) and returns the file. */
    fun exportToFile(context: Context): File? = runCatching {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        File(dir, "wifi-keeper-log.txt").also { it.writeText(exportText(context)) }
    }.getOrNull()
}
