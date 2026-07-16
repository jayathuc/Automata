package com.jayathu.automata.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.jayathu.automata.engine.AutomationEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class AutomataAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "AutomataA11y"

        /** Packages the service is allowed to interact with */
        val ALLOWED_PACKAGES = setOf(
            "com.pickme.passenger",
            "com.ubercab",
            // System packages needed for navigation (home screen, settings, launcher)
            "com.android.launcher",
            "com.android.launcher3",
            "com.google.android.apps.nexuslauncher",
            "com.sec.android.app.launcher",       // Samsung
            "com.miui.home",                       // Xiaomi
            "com.huawei.android.launcher",         // Huawei
            "com.android.settings",
            "android",                             // System UI / dialogs
            "com.android.systemui"
        )

        private val _instance = MutableStateFlow<AutomataAccessibilityService?>(null)
        val instance: StateFlow<AutomataAccessibilityService?> = _instance.asStateFlow()

        val isRunning: Boolean
            get() = _instance.value != null
    }

    private var engine: AutomationEngine? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Create the engine BEFORE publishing the instance. Observers key off
        // the instance StateFlow and immediately read getEngine(); with
        // Dispatchers.Main.immediate, publishing first can synchronously resume
        // a collector while engine is still null, so it never subscribes to the
        // engine's state flow and the dashboard step text freezes for the whole
        // run (banner stuck on "Getting ready" during a race).
        engine = AutomationEngine(this)
        _instance.value = this
        Log.i(TAG, "Accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // Only forward events from allowed packages to the engine
        val pkg = event.packageName?.toString() ?: return
        if (pkg in ALLOWED_PACKAGES) {
            engine?.onAccessibilityEvent(event)
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "Accessibility service interrupted")
    }

    override fun onDestroy() {
        engine?.shutdown()
        engine = null
        _instance.value = null
        Log.i(TAG, "Accessibility service destroyed")
        super.onDestroy()
    }

    fun getEngine(): AutomationEngine? = engine

    fun getRootNode(): AccessibilityNodeInfo? = rootInActiveWindow

    /**
     * Screen Y of the on-screen keyboard's top edge, or null if no IME window
     * is currently showing. Used to keep OCR taps from landing on keyboard
     * keys: absolute pixel bands tuned on one phone put the keyboard's letter
     * row inside the "search results" band on shorter/lower-density screens.
     * Requires flagRetrieveInteractiveWindows on the service config.
     */
    fun getKeyboardTop(): Int? {
        return try {
            windows
                ?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                ?.let { imeWindow ->
                    val bounds = Rect()
                    imeWindow.getBoundsInScreen(bounds)
                    if (bounds.height() > 0) bounds.top else null
                }
        } catch (e: Exception) {
            Log.w(TAG, "Could not read IME window bounds: ${e.message}")
            null
        }
    }
}
