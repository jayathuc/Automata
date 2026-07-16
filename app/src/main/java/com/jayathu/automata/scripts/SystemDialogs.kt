package com.jayathu.automata.scripts

import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.jayathu.automata.engine.ActionExecutor
import com.jayathu.automata.engine.AutomationStep
import com.jayathu.automata.engine.NodeFinder
import com.jayathu.automata.engine.StepResult
import com.jayathu.automata.service.AutomataAccessibilityService
import kotlinx.coroutines.delay

/**
 * Handlers for Android's own system dialogs that can appear on top of the
 * ride apps, and for detecting when a ride app is not in English.
 *
 * Everything here matches by view-resource-id first, which is
 * language-independent: the runtime permission dialog reads the same in
 * English, Sinhala, or Tamil because the button IDs never change. Text
 * matching is only a fallback for OEM builds with non-standard IDs.
 */
object SystemDialogs {

    private const val TAG = "SystemDialogs"

    // The runtime permission dialog lives in the permission controller (API
    // 30+) or the package installer (older). OEMs sometimes prefix with
    // "com.google."; a substring match covers all of them.
    private val PERMISSION_DIALOG_PACKAGES = listOf(
        "permissioncontroller",
        "packageinstaller"
    )

    // View-id suffixes. Matched with endsWith so the package prefix
    // (com.android / com.google.android) does not matter.
    private const val ID_ALLOW_FOREGROUND = "permission_allow_foreground_only_button"
    private const val ID_ALLOW_ONE_TIME = "permission_allow_one_time_button"
    private const val ID_ALLOW = "permission_allow_button"
    private const val ID_ACCURACY_FINE = "permission_location_accuracy_radio_fine"

    // English text fallbacks for non-standard permission dialogs.
    private val PRECISE_TEXTS = listOf("Precise")
    private val ALLOW_WHILE_USING_TEXTS = listOf(
        "While using the app", "Allow only while using the app", "Only this time", "Allow"
    )

    // Unicode blocks: Sinhala U+0D80..U+0DFF, Tamil U+0B80..U+0BFF.
    private fun Char.isSinhalaOrTamil(): Boolean =
        this in '඀'..'෿' || this in '஀'..'௿'

    fun isPermissionDialog(root: AccessibilityNodeInfo?): Boolean {
        val pkg = root?.packageName?.toString() ?: return false
        return PERMISSION_DIALOG_PACKAGES.any { pkg.contains(it) }
    }

    private fun findByIdSuffix(root: AccessibilityNodeInfo?, suffix: String): AccessibilityNodeInfo? {
        root ?: return null
        return NodeFinder.findAllNodesRecursive(root) {
            it.viewIdResourceName?.endsWith(suffix) == true
        }.firstOrNull()
    }

    private fun findByAnyText(root: AccessibilityNodeInfo?, texts: List<String>): AccessibilityNodeInfo? {
        root ?: return null
        for (t in texts) {
            NodeFinder.findByText(root, t)?.let { node ->
                return NodeFinder.findClickableParent(node) ?: node
            }
        }
        return null
    }

    /**
     * If a location permission dialog is showing, choose Precise accuracy and
     * grant "while using the app". Returns true if a button was tapped.
     */
    suspend fun handleLocationPermissionDialog(service: AutomataAccessibilityService): Boolean {
        val root = service.getRootNode() ?: return false
        if (!isPermissionDialog(root)) return false

        // Choose Precise if the accuracy radios are present (Android 12+).
        val fineRadio = findByIdSuffix(root, ID_ACCURACY_FINE)
            ?: findByAnyText(root, PRECISE_TEXTS)
        if (fineRadio != null) {
            ActionExecutor.click(fineRadio)
            Log.i(TAG, "Selected Precise location accuracy")
            delay(400)
        }

        // Grant, preferring foreground-only over one-time over plain allow.
        val freshRoot = service.getRootNode() ?: root
        val allowButton = findByIdSuffix(freshRoot, ID_ALLOW_FOREGROUND)
            ?: findByIdSuffix(freshRoot, ID_ALLOW_ONE_TIME)
            ?: findByIdSuffix(freshRoot, ID_ALLOW)
            ?: findByAnyText(freshRoot, ALLOW_WHILE_USING_TEXTS)

        return if (allowButton != null) {
            ActionExecutor.click(allowButton)
            Log.i(TAG, "Granted location permission (while using the app)")
            delay(600)
            true
        } else {
            Log.w(TAG, "Permission dialog present but no allow button found")
            false
        }
    }

    /**
     * A step that grants the location permission dialog if the ride app raises
     * one shortly after launch. Non-blocking: skips when no dialog appears.
     *
     * @param appPackage the ride app package; once it is back in the
     *   foreground with no dialog, the step is done.
     */
    fun grantLocationPermissionStep(appPackage: String) = AutomationStep(
        name = "Grant location permission if asked",
        waitCondition = { true },
        timeoutMs = 8_000,
        maxRetries = 0,
        action = { _, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Skip("No accessibility service")

            var handledAny = false
            val deadline = System.currentTimeMillis() + 6_000
            var stableAppFrames = 0

            while (System.currentTimeMillis() < deadline) {
                val root = service.getRootNode()
                when {
                    isPermissionDialog(root) -> {
                        val handled = handleLocationPermissionDialog(service)
                        handledAny = handledAny || handled
                        // A second dialog (e.g. background location) may follow
                        stableAppFrames = 0
                        delay(500)
                    }
                    root?.packageName?.toString() == appPackage -> {
                        // Back in the ride app. Require two stable frames so we
                        // don't exit during the brief gap before a dialog shows.
                        stableAppFrames++
                        if (handledAny || stableAppFrames >= 2) break
                        delay(500)
                    }
                    else -> {
                        stableAppFrames = 0
                        delay(400)
                    }
                }
            }

            if (handledAny) StepResult.Success
            else StepResult.Skip("No location permission dialog appeared")
        }
    )

    // Below these thresholds we treat the screen as English. Requiring the
    // local scripts to both clear a floor AND outnumber Latin letters stops a
    // single saved/recent address in Sinhala or Tamil (common on Sri Lankan
    // ride accounts) from being read as "the whole app is not in English".
    private const val NON_ENGLISH_MIN_CHARS = 12

    /**
     * True only when Sinhala or Tamil text clearly dominates the screen, i.e.
     * the ride app itself is set to that language, not merely that one address
     * on an otherwise English screen is in it. Used to fail fast with a clear
     * message, because the OCR engine (ML Kit Latin) cannot read those scripts.
     */
    fun isNonEnglishUi(root: AccessibilityNodeInfo?): Boolean {
        root ?: return false
        var localScript = 0
        var latin = 0
        NodeFinder.findAllNodesRecursive(root) { true }.forEach { node ->
            val text = (node.text?.toString() ?: "") + " " +
                (node.contentDescription?.toString() ?: "")
            for (c in text) {
                when {
                    c.isSinhalaOrTamil() -> localScript++
                    c in 'A'..'Z' || c in 'a'..'z' -> latin++
                }
            }
        }
        return localScript >= NON_ENGLISH_MIN_CHARS && localScript > latin
    }
}
