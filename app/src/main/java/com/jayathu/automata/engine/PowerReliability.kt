package com.jayathu.automata.engine

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.util.Log

/**
 * Battery-optimization helpers. Aggressive OEM power management (common on
 * budget Unisoc/MediaTek devices and skins like MyOS, MIUI, ColorOS) kills
 * background processes, which silently tears down the accessibility service
 * and notification listener. Android does not let an app re-enable its own
 * accessibility service, so the only real fix is to stop the kill: exempt the
 * app from battery optimization and let the user apply the OEM-specific
 * auto-start settings.
 */
object PowerReliability {

    private const val TAG = "PowerReliability"

    /** True if the app is already exempt from battery optimization. */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return true
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * Ask the system to exempt the app from battery optimization. Shows the
     * one-tap system dialog where available; falls back to the battery
     * optimization list if the OEM blocks the direct request.
     */
    @SuppressLint("BatteryLife")
    fun requestDisableBatteryOptimization(context: Context) {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (!launch(context, direct)) {
            openBatteryOptimizationSettings(context)
        }
    }

    /** Open the full battery-optimization app list as a fallback. */
    fun openBatteryOptimizationSettings(context: Context) {
        val list = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (!launch(context, list)) {
            // Last resort: this app's system settings page
            val appDetails = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            launch(context, appDetails)
        }
    }

    private fun launch(context: Context, intent: Intent): Boolean {
        return try {
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not start ${intent.action}: ${e.message}")
            false
        }
    }
}
