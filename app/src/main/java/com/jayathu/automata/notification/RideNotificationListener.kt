package com.jayathu.automata.notification

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.jayathu.automata.data.model.RideApp
import com.jayathu.automata.engine.SecureLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class RideConfirmation(
    val app: RideApp,
    val driverName: String?,
    val vehicleInfo: String?,
    val rawText: String
)

class RideNotificationListener : NotificationListenerService() {

    companion object {
        private const val TAG = "RideNotifListener"

        private val _confirmation = MutableStateFlow<RideConfirmation?>(null)
        val confirmation: StateFlow<RideConfirmation?> = _confirmation.asStateFlow()

        // Fires when PickMe posts a "no vehicle found" notification (e.g.
        // "Sorry, we are unable to find a vehicle. Please try another
        // vehicle option or call 1331"). Race mode watches this and re-taps
        // the search button in PickMe so the search continues instead of
        // dying at the "delay due to high demand" screen.
        private val _pickMeNoVehicle = MutableStateFlow<String?>(null)
        val pickMeNoVehicle: StateFlow<String?> = _pickMeNoVehicle.asStateFlow()

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        // Live reference to the bound service, used by clearActiveRideAppNotifications()
        // to dismiss stale notifications via cancelNotification(key). Only set while
        // the system has the listener bound — null otherwise.
        @Volatile
        private var instance: RideNotificationListener? = null

        fun clearConfirmation() {
            _confirmation.value = null
        }

        fun clearPickMeNoVehicle() {
            _pickMeNoVehicle.value = null
        }

        /**
         * Dismiss any currently-posted notifications from PickMe and Uber.
         * Called at race arm time to prevent two false-positive classes:
         *   1. An old "Booking confirmed" / "Pick up in N min" from a prior
         *      ride still in the tray being updated mid-race — the update
         *      re-fires onNotificationPosted with stale-but-matching text.
         *   2. Leftover state that might be replayed if the listener rebinds
         *      during the race (shouldn't normally happen, but belt+braces).
         * After this runs, any matching onNotificationPosted must be a fresh
         * notification reflecting an actual current ride.
         */
        fun clearActiveRideAppNotifications() {
            val svc = instance
            if (svc == null) {
                Log.w(TAG, "Cannot clear active notifications — listener not bound")
                return
            }
            try {
                val active = svc.activeNotifications ?: return
                var cleared = 0
                for (sbn in active) {
                    if (sbn.packageName == RideApp.PICKME.packageName ||
                        sbn.packageName == RideApp.UBER.packageName
                    ) {
                        svc.cancelNotification(sbn.key)
                        cleared++
                    }
                }
                if (cleared > 0) {
                    Log.i(TAG, "Cleared $cleared stale ride-app notification(s)")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to clear active ride-app notifications: ${e.message}")
            }
        }

        /**
         * Checks the system-level grant for notification access. Unlike
         * [isConnected] (which only flips true after Android binds the service),
         * this returns true the moment the user toggles access on in Settings —
         * even before the bind happens.
         */
        fun hasNotificationAccess(context: Context): Boolean {
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            val myPackage = context.packageName
            return flat.split(":").any { entry ->
                ComponentName.unflattenFromString(entry)?.packageName == myPackage
            }
        }

        /**
         * Ask the system to re-bind the listener. Useful when access is granted
         * but the service hasn't been bound yet (fresh install, update,
         * force-stop, process death).
         */
        fun tryRebind(context: Context) {
            try {
                requestRebind(ComponentName(context, RideNotificationListener::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "requestRebind failed: ${e.message}")
            }
        }

        /** Deep-link to the system "Notification access" settings screen. */
        fun openNotificationAccessSettings(context: Context) {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }

        // Keywords that indicate a ride has been confirmed.
        // Matched case-insensitively against "$title $text" in onNotificationPosted.
        private val PICKME_CONFIRM_KEYWORDS = listOf(
            "booking confirmed", // title "Booking confirmed" / text "your booking has been confirmed ..."
            "driver nearby"      // alt confirmation notification — title "Driver Nearby"
        )

        // Keywords that indicate PickMe failed to find a driver and the user
        // needs to re-search. Matched against "$title $text" lowercase.
        private val PICKME_NO_VEHICLE_KEYWORDS = listOf(
            "could not find a vehicle",
            "unable to find a vehicle",
            "no vehicles available",
            "try another vehicle"
        )

        private val UBER_CONFIRM_KEYWORDS = listOf(
            // "Pick up in 3 minutes" (number varies with driver distance).
            // The separate "Use pin NNNN" notification won't match.
            "pick up in",
            // Backup signal — fires when the driver starts moving toward pickup.
            "your driver is on the way"
        )
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        _isConnected.value = true
        Log.i(TAG, "Notification listener connected")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        instance = null
        _isConnected.value = false
        Log.i(TAG, "Notification listener disconnected")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val packageName = sbn.packageName

        val app = when (packageName) {
            RideApp.PICKME.packageName -> RideApp.PICKME
            RideApp.UBER.packageName -> RideApp.UBER
            else -> return // Not a ride app notification
        }

        val extras = sbn.notification.extras
        val title = extras.getCharSequence("android.title")?.toString() ?: ""
        val text = extras.getCharSequence("android.text")?.toString() ?: ""
        val fullText = "$title $text".lowercase()

        SecureLog.verbose(TAG, "Notification from ${app.displayName}: title=$title, text=$text")

        // PickMe-only: check for "no vehicle" notification first. This
        // shouldn't clash with confirmation keywords, but ordering makes it
        // explicit that a no-vehicle post never counts as a confirmation.
        if (app == RideApp.PICKME &&
            PICKME_NO_VEHICLE_KEYWORDS.any { fullText.contains(it) }
        ) {
            Log.i(TAG, "PickMe 'no vehicle' notification detected — signalling retry")
            _pickMeNoVehicle.value = "$title: $text"
            return
        }

        val keywords = when (app) {
            RideApp.PICKME -> PICKME_CONFIRM_KEYWORDS
            RideApp.UBER -> UBER_CONFIRM_KEYWORDS
        }

        if (keywords.any { fullText.contains(it) }) {
            val newConfirmation = RideConfirmation(
                app = app,
                driverName = extractDriverName(title, text),
                vehicleInfo = null,
                rawText = "$title: $text"
            )
            // compareAndSet ensures only the FIRST confirmation wins the race.
            // Without this, two apps confirming within milliseconds of each
            // other would have the later write clobber the earlier one — the
            // opposite of what race mode wants.
            if (_confirmation.compareAndSet(null, newConfirmation)) {
                Log.i(TAG, "Ride confirmation detected from ${app.displayName}!")
            } else {
                Log.i(TAG, "Ignoring ${app.displayName} notification — another app already won the race")
            }
        }
    }

    private fun extractDriverName(title: String, text: String): String? {
        // Simple heuristic: driver name is often in the title
        return if (title.isNotBlank() && !title.contains("ride", ignoreCase = true)) {
            title
        } else {
            null
        }
    }
}
