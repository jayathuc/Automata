package com.jayathu.automata.data

import android.content.Context
import android.content.SharedPreferences
import com.jayathu.automata.data.model.DecisionMode
import com.jayathu.automata.data.model.MapProvider
import com.jayathu.automata.data.model.RideApp

class PreferencesManager(context: Context) {

    companion object {
        private const val PREFS_NAME = "automata_prefs"
        private const val KEY_AUTO_ENABLE_LOCATION = "auto_enable_location"
        private const val KEY_DEBUG_MODE = "debug_mode"
        private const val KEY_AUTO_BYPASS_SOMEONE_ELSE = "auto_bypass_someone_else"
        private const val KEY_OVERLAY_DURATION = "overlay_duration_seconds"
        private const val KEY_SHOW_COMPARISON_OVERLAY = "show_comparison_overlay"
        private const val KEY_AUTO_CLOSE_APPS = "auto_close_apps"
        private const val KEY_DEFAULT_DECISION_MODE = "default_decision_mode"
        private const val KEY_NOTIFICATION_SOUND = "notification_sound"
        private const val KEY_PREFERRED_APP = "preferred_app"
        private const val KEY_SHOW_RUN_WARNING = "show_run_warning"
        private const val KEY_MAP_PROVIDER = "map_provider"
        private const val KEY_GOOGLE_MAPS_API_KEY = "google_maps_api_key"
        private const val KEY_HAS_SEEN_ONBOARDING = "has_seen_onboarding"
        private const val KEY_SHAKE_TO_REPORT = "shake_to_report"
        private const val KEY_BATTERY_BANNER_DISMISSED = "battery_banner_dismissed"
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var autoEnableLocation: Boolean
        get() = prefs.getBoolean(KEY_AUTO_ENABLE_LOCATION, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_ENABLE_LOCATION, value).apply()

    var debugMode: Boolean
        get() = prefs.getBoolean(KEY_DEBUG_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_DEBUG_MODE, value).apply()

    var autoBypassSomeoneElse: Boolean
        get() = prefs.getBoolean(KEY_AUTO_BYPASS_SOMEONE_ELSE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_BYPASS_SOMEONE_ELSE, value).apply()

    var overlayDurationSeconds: Int
        get() = prefs.getInt(KEY_OVERLAY_DURATION, 8)
        set(value) = prefs.edit().putInt(KEY_OVERLAY_DURATION, value).apply()

    var showComparisonOverlay: Boolean
        get() = prefs.getBoolean(KEY_SHOW_COMPARISON_OVERLAY, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_COMPARISON_OVERLAY, value).apply()

    var autoCloseApps: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CLOSE_APPS, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CLOSE_APPS, value).apply()

    var defaultDecisionMode: DecisionMode
        get() = try {
            DecisionMode.valueOf(prefs.getString(KEY_DEFAULT_DECISION_MODE, DecisionMode.CHEAPEST.name)!!)
        } catch (_: Exception) {
            DecisionMode.CHEAPEST
        }
        set(value) = prefs.edit().putString(KEY_DEFAULT_DECISION_MODE, value.name).apply()

    var notificationSound: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATION_SOUND, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFICATION_SOUND, value).apply()

    var showRunWarning: Boolean
        get() = prefs.getBoolean(KEY_SHOW_RUN_WARNING, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_RUN_WARNING, value).apply()

    var mapProvider: MapProvider
        get() = try {
            MapProvider.valueOf(prefs.getString(KEY_MAP_PROVIDER, MapProvider.OPENSTREETMAP.name)!!)
        } catch (_: Exception) {
            MapProvider.OPENSTREETMAP
        }
        set(value) = prefs.edit().putString(KEY_MAP_PROVIDER, value.name).apply()

    var googleMapsApiKey: String
        get() = prefs.getString(KEY_GOOGLE_MAPS_API_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_GOOGLE_MAPS_API_KEY, value).apply()

    var preferredApp: RideApp
        get() = try {
            RideApp.valueOf(prefs.getString(KEY_PREFERRED_APP, RideApp.PICKME.name)!!)
        } catch (_: Exception) {
            RideApp.PICKME
        }
        set(value) = prefs.edit().putString(KEY_PREFERRED_APP, value.name).apply()

    var hasSeenOnboarding: Boolean
        get() = prefs.getBoolean(KEY_HAS_SEEN_ONBOARDING, false)
        set(value) = prefs.edit().putBoolean(KEY_HAS_SEEN_ONBOARDING, value).apply()

    var shakeToReport: Boolean
        get() = prefs.getBoolean(KEY_SHAKE_TO_REPORT, false)
        set(value) = prefs.edit().putBoolean(KEY_SHAKE_TO_REPORT, value).apply()

    var batteryBannerDismissed: Boolean
        get() = prefs.getBoolean(KEY_BATTERY_BANNER_DISMISSED, false)
        set(value) = prefs.edit().putBoolean(KEY_BATTERY_BANNER_DISMISSED, value).apply()
}
