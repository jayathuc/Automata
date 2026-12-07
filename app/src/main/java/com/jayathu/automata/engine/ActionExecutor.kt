package com.jayathu.automata.engine

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.abs

object ActionExecutor {

    private const val TAG = "ActionExecutor"

    fun click(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        if (node.isClickable) {
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        val clickable = NodeFinder.findClickableParent(node)
        return clickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
    }

    // ===== Rapid, readiness-gated detection =====
    //
    // These replace the "wait a fixed delay, then tap" pattern. They poll
    // aggressively for the target and tap the instant it is present AND ready,
    // where "ready" must hold across [stableFrames] consecutive polls. For OCR
    // taps that also means the same position on every poll, so a button that
    // is still animating in is not tapped early. Fast when the target appears,
    // still safe when it lags.

    /**
     * Polls the accessibility tree for a node matching [predicate] and returns
     * it as soon as it appears, without tapping. Replaces fixed "wait N seconds
     * for a screen to load" delays. Returns null on timeout.
     */
    suspend fun waitForNode(
        rootProvider: () -> AccessibilityNodeInfo?,
        timeoutMs: Long = 6000L,
        pollMs: Long = 75L,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val match = rootProvider()?.let { root ->
                NodeFinder.findNodeRecursive(root) { n -> predicate(n) }
            }
            if (match != null) return match
            delay(pollMs)
        }
        return null
    }

    /**
     * Polls the accessibility tree for a node matching [predicate] and clicks
     * it once it has been present, enabled, and clickable (itself or via an
     * ancestor) for [stableFrames] consecutive polls. Position is not checked:
     * ACTION_CLICK does not depend on where the node is drawn. Best for apps
     * that expose a real node tree (e.g. Uber). Returns true if a click was
     * performed.
     */
    suspend fun tapNodeWhenReady(
        rootProvider: () -> AccessibilityNodeInfo?,
        timeoutMs: Long = 8000L,
        pollMs: Long = 60L,
        stableFrames: Int = 2,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var stable = 0
        while (System.currentTimeMillis() < deadline) {
            val match = rootProvider()?.let { root ->
                NodeFinder.findNodeRecursive(root) { n -> predicate(n) }
            }
            // Ready = present and interactable (clickable itself or via a
            // clickable ancestor, and enabled).
            val ready = match != null && match.isEnabled &&
                (match.isClickable || NodeFinder.findClickableParent(match) != null)
            if (ready) {
                stable++
                if (stable >= stableFrames) return click(match)
            } else {
                stable = 0
            }
            delay(pollMs)
        }
        return false
    }

    /**
     * Polls OCR for a text block matching [matcher] and taps its center as soon
     * as it appears at a stable position across consecutive reads. Needed for
     * Flutter screens (e.g. PickMe) that do not expose tappable nodes. The OCR
     * pass (paced by ScreenReader's capture interval) is itself the poll
     * interval. A failed capture is ignored rather than counted as "target
     * gone". Returns true if a tap was performed.
     */
    suspend fun tapTextWhenReady(
        service: AccessibilityService,
        region: Rect? = null,
        timeoutMs: Long = 8000L,
        stableFrames: Int = 2,
        stableTolerancePx: Int = 15,
        // When several blocks match, pick the bottom-most one. Useful when a
        // title and a button share a word and the button sits lower.
        preferLowest: Boolean = false,
        matcher: (OcrTextBlock) -> Boolean
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastCx = -1
        var lastCy = -1
        var stable = 0
        while (System.currentTimeMillis() < deadline) {
            val ocr = if (region != null) {
                ScreenReader.captureAndReadRegion(service, region)
            } else {
                ScreenReader.captureAndRead(service)
            }
            if (ocr == null) {
                // Capture or OCR failed: no evidence either way, so keep the
                // stability count and try again shortly.
                delay(100)
                continue
            }
            val matches = ocr.blocks.filter { it.bounds != null && matcher(it) }
            val bounds = if (preferLowest) {
                matches.maxByOrNull { it.bounds!!.top }?.bounds
            } else {
                matches.firstOrNull()?.bounds
            }
            if (bounds != null) {
                val cx = bounds.centerX()
                val cy = bounds.centerY()
                if (lastCx >= 0 && abs(cx - lastCx) <= stableTolerancePx && abs(cy - lastCy) <= stableTolerancePx) {
                    stable++
                } else {
                    stable = 1
                }
                lastCx = cx
                lastCy = cy
                if (stable >= stableFrames) {
                    return tapAtCoordinates(service, cx.toFloat(), cy.toFloat())
                }
            } else {
                stable = 0
                lastCx = -1
                lastCy = -1
            }
        }
        return false
    }

    fun setText(node: AccessibilityNodeInfo?, text: String): Boolean {
        if (node == null) return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun scrollForward(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        if (node.isScrollable) {
            return node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        }
        var current = node.parent
        while (current != null) {
            if (current.isScrollable) {
                return current.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
            current = current.parent
        }
        return false
    }

    fun scrollBackward(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        if (node.isScrollable) {
            return node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        }
        var current = node.parent
        while (current != null) {
            if (current.isScrollable) {
                return current.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            }
            current = current.parent
        }
        return false
    }

    fun pressBack(service: AccessibilityService): Boolean {
        return service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    }

    fun pressHome(service: AccessibilityService): Boolean {
        return service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
    }

    fun openRecents(service: AccessibilityService): Boolean {
        return service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
    }

    fun longClick(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        return node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
    }

    fun clearText(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    suspend fun clickAndWait(node: AccessibilityNodeInfo?, waitMs: Long = 500): Boolean {
        val result = click(node)
        if (result) delay(waitMs)
        return result
    }

    suspend fun setTextAndWait(node: AccessibilityNodeInfo?, text: String, waitMs: Long = 500): Boolean {
        val result = setText(node, text)
        if (result) delay(waitMs)
        return result
    }

    /**
     * Simulates typing by progressively setting text one character at a time.
     * Each ACTION_SET_TEXT call adds one more character, which triggers the
     * app's TextWatcher/autocomplete listener on each change.
     * Only types the last few characters individually — pastes the bulk first for speed.
     */
    suspend fun setTextWithRetrigger(node: AccessibilityNodeInfo?, text: String, typeLastChars: Int = 5, perCharDelayMs: Long = 50): Boolean {
        if (node == null) return false
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

        // For short text, type entirely character by character
        val startTypingAt = if (text.length <= typeLastChars) 0 else text.length - typeLastChars

        // Paste the bulk prefix instantly (if any)
        if (startTypingAt > 0) {
            val bulk = text.substring(0, startTypingAt)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, bulk)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            delay(100)
        }

        // Type remaining characters one by one
        var result = true
        for (i in startTypingAt until text.length) {
            val partial = text.substring(0, i + 1)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, partial)
            }
            result = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            delay(perCharDelayMs)
        }
        // Final wait for search results to populate
        delay(400)
        return result
    }

    // ===== Screen metrics =====

    /**
     * Returns (width, height) in pixels for the current display.
     */
    fun getScreenSize(service: AccessibilityService): Pair<Int, Int> {
        val wm = service.getSystemService(AccessibilityService.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getMetrics(metrics)
        return Pair(metrics.widthPixels, metrics.heightPixels)
    }

    fun screenCenterX(service: AccessibilityService): Float {
        return getScreenSize(service).first / 2f
    }

    // ===== Coordinate-based gestures (for Flutter/cross-platform apps) =====

    /**
     * Tap at absolute screen coordinates using dispatchGesture.
     * Works even when accessibility nodes have no text/IDs (e.g., Flutter apps).
     */
    suspend fun tapAtCoordinates(service: AccessibilityService, x: Float, y: Float, durationMs: Long = 100): Boolean {
        Log.i(TAG, "Tapping at coordinates ($x, $y) duration=${durationMs}ms")
        // Use a tiny 1px line instead of a single point to ensure proper
        // DOWN → MOVE → UP touch event sequence (needed for Flutter apps)
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x + 1f, y)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()

        val result = dispatchGestureAndWait(service, gesture)
        Log.i(TAG, "Tap at ($x, $y) result: $result")
        return result
    }

    /**
     * Tap at percentage-based coordinates (0.0-1.0) relative to screen size.
     * This makes coordinates device-independent.
     */
    suspend fun tapAtPercent(
        service: AccessibilityService,
        xPercent: Float,
        yPercent: Float,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        val x = xPercent * screenWidth
        val y = yPercent * screenHeight
        return tapAtCoordinates(service, x, y)
    }

    /**
     * Long press at absolute screen coordinates.
     */
    suspend fun longPressAtCoordinates(service: AccessibilityService, x: Float, y: Float, durationMs: Long = 1000): Boolean {
        Log.d(TAG, "Long pressing at ($x, $y) for ${durationMs}ms")
        val path = Path().apply {
            moveTo(x, y)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()

        return dispatchGestureAndWait(service, gesture)
    }

    /**
     * Swipe gesture from one point to another.
     */
    suspend fun swipe(
        service: AccessibilityService,
        startX: Float, startY: Float,
        endX: Float, endY: Float,
        durationMs: Long = 300
    ): Boolean {
        Log.d(TAG, "Swiping from ($startX,$startY) to ($endX,$endY)")
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()

        return dispatchGestureAndWait(service, gesture)
    }

    /**
     * Taps the center of [node]'s on-screen bounds with a real gesture. Use it
     * when ACTION_CLICK is ignored (custom views that only react to touch
     * events). Returns false if [node] is null or the gesture is not delivered.
     */
    suspend fun tapNodeCenter(service: AccessibilityService, node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        return tapAtCoordinates(service, bounds.centerX().toFloat(), bounds.centerY().toFloat())
    }

    private suspend fun dispatchGestureAndWait(
        service: AccessibilityService,
        gesture: GestureDescription
    ): Boolean = suspendCancellableCoroutine { continuation ->
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                Log.d(TAG, "Gesture completed successfully")
                if (continuation.isActive) continuation.resume(true)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.w(TAG, "Gesture was CANCELLED by system")
                if (continuation.isActive) continuation.resume(false)
            }
        }

        Log.d(TAG, "Dispatching gesture with ${gesture.strokeCount} stroke(s)")
        val dispatched = service.dispatchGesture(gesture, callback, null)
        Log.d(TAG, "dispatchGesture returned: $dispatched")
        if (!dispatched) {
            Log.e(TAG, "Failed to dispatch gesture - service may not support gestures")
            if (continuation.isActive) continuation.resume(false)
        }
    }
}
