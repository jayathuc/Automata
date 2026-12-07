package com.jayathu.automata.scripts

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.provider.Settings
import android.util.Log
import com.jayathu.automata.engine.ActionExecutor
import com.jayathu.automata.engine.SecureLog
import com.jayathu.automata.engine.AutomationEngine
import com.jayathu.automata.engine.AutomationStep
import com.jayathu.automata.engine.NodeFinder
import com.jayathu.automata.engine.ScreenReader
import com.jayathu.automata.engine.StepResult
import com.jayathu.automata.service.AutomataAccessibilityService

/**
 * PickMe automation script using coordinate-based tapping + OCR.
 *
 * PickMe is a Flutter app with minimal accessibility, so we use:
 * - dispatchGesture() to tap at screen coordinates
 * - AccessibilityService.takeScreenshot() + ML Kit OCR to read text
 *
 * Actual PickMe flow:
 *   1. Home screen: shows map with "Where are you going?" search bar
 *   2. Tap search bar → PICKUP/DROP screen with:
 *      - PICKUP field (auto-filled with "Your Location")
 *      - DROP field (placeholder "Where are you going?")
 *      - Saved Addresses list
 *      - Keyboard visible
 *   3. Tap DROP field → type destination → search results appear
 *   4. Tap search result → map view with ride options panel
 *   5. Ride options panel shows vehicle types + prices + "Book Now"
 *   6. Read price (we do NOT book — only read for comparison)
 */
object PickMeScript {

    private const val TAG = "PickMeScript"
    private const val PACKAGE = "com.pickme.passenger"

    // Plus Codes contain a '+' and match this pattern (e.g. "6JRXVVW4+8GQ")
    private val PLUS_CODE_REGEX = Regex("^[2-9A-Z]{4,8}\\+[2-9A-Z]{2,4}$", RegexOption.IGNORE_CASE)
    private fun isPlusCode(text: String) = PLUS_CODE_REGEX.matches(text.trim())
    /** Screen center X, computed dynamically per-action from actual display metrics. */
    private fun screenCenterX(service: android.accessibilityservice.AccessibilityService): Float =
        ActionExecutor.screenCenterX(service)

    /**
     * Fix OCR-dropped decimal points in prices.
     * Sri Lankan ride prices are typically 100–9999 LKR with 2 decimal places.
     * If OCR drops the dot (e.g. "63969" instead of "639.69"), detect and fix it.
     */
    private fun normalizePrice(price: String): String {
        if (price.contains(".")) return price

        val value = price.toDoubleOrNull() ?: return price

        if (value >= 10000 && price.length >= 5) {
            val corrected = price.substring(0, price.length - 2) + "." + price.substring(price.length - 2)
            SecureLog.i(TAG, "Price normalization: '$price' → '$corrected' (likely dropped decimal)")
            return corrected
        }

        return price
    }

    /**
     * Map generic ride type names to PickMe-specific names.
     * PickMe uses "Bike" for motorcycle rides, while Uber uses "Moto".
     */
    private fun mapRideType(rideType: String): String {
        return when (rideType.lowercase()) {
            "moto", "bike", "motorcycle" -> "Bike"
            "tuk", "tuktuk", "three-wheeler" -> "Tuk"
            "car", "zip" -> "Flex"
            "flex", "mini", "nano" -> rideType
            else -> rideType
        }
    }

    fun buildSteps(context: Context, destination: String, rideType: String, pickupAddress: String = ""): List<AutomationStep> {
        val mappedType = mapRideType(rideType)
        val steps = mutableListOf(
            verifyAppInstalled(context),
            launchApp(context),
            SystemDialogs.grantLocationPermissionStep(PACKAGE),
            checkAppSetupComplete(),
            waitForHomeScreen(),
            checkAppLanguage(),
            dismissRatePreviousRidePopup(),
            handleRidesUnavailable(context),
            checkAndEnableLocation(context),
            tapSearchBar()
        )

        // Set pickup location if provided
        if (pickupAddress.isNotBlank()) {
            steps.add(tapPickupFieldAndEnterAddress(pickupAddress))
            steps.add(selectPickupSearchResult(pickupAddress))
        }

        steps.addAll(listOf(
            tapDropFieldAndEnterDestination(destination),
            selectSearchResult(destination),
            waitForRideOptions(),
            selectRideType(mappedType),
            readPriceViaOcr(mappedType)
        ))

        return steps
    }

    /**
     * Race-mode booking from a cold launch. Mirrors the proven navigation in
     * [buildSteps] (which powers Cheapest/Fastest) but skips the price-read
     * stage, then appends the booking tail. The earlier monolithic
     * `ensureOnRideOptionsScreen` path skipped the setup/home-screen wait,
     * which made cold launches unreliable.
     */
    fun buildBookingSteps(context: Context, destination: String, rideType: String, pickupAddress: String = ""): List<AutomationStep> {
        val mappedType = mapRideType(rideType)
        val steps = mutableListOf(
            verifyAppInstalled(context),
            launchApp(context),
            SystemDialogs.grantLocationPermissionStep(PACKAGE),
            checkAppSetupComplete(),
            waitForHomeScreen(),
            checkAppLanguage(),
            dismissRatePreviousRidePopup(),
            handleRidesUnavailable(context),
            checkAndEnableLocation(context),
            tapSearchBar()
        )

        if (pickupAddress.isNotBlank()) {
            steps.add(tapPickupFieldAndEnterAddress(pickupAddress))
            steps.add(selectPickupSearchResult(pickupAddress))
        }

        steps.add(tapDropFieldAndEnterDestination(destination))
        steps.add(selectSearchResult(destination))
        steps.add(waitForRideOptions())
        steps.add(selectRideType(mappedType))
        // Skip readPriceViaOcr — race mode doesn't need prices. Proceed to book.
        steps.add(tapBookNow())
        steps.add(tapConfirmPickup())
        return steps
    }

    /**
     * Quick booking steps — brings PickMe back to foreground (still on ride options screen)
     * and taps Book Now. Used when the app was already navigated during price reading.
     */
    fun buildQuickBookingSteps(context: Context): List<AutomationStep> {
        return listOf(
            resumeApp(context),
            tapBookNow(),
            tapConfirmPickup()
        )
    }

    private fun verifyAppInstalled(context: Context) = AutomationStep(
        name = "Verify PickMe installed",
        waitCondition = { true },
        timeoutMs = 5_000,
        action = { _, _ ->
            if (AutomationEngine.isAppInstalled(context, PACKAGE)) {
                StepResult.Success
            } else {
                StepResult.Failure("PickMe app is not installed")
            }
        }
    )

    private fun resumeApp(context: Context) = AutomationStep(
        name = "Resume PickMe",
        waitCondition = { true },
        timeoutMs = 5_000,
        delayAfterMs = 300,
        action = { _, _ ->
            if (AutomationEngine.bringToForeground(context, PACKAGE)) {
                Log.i(TAG, "Bringing PickMe back to foreground")
                awaitForeground()
                StepResult.Success
            } else {
                StepResult.Failure("Could not resume PickMe")
            }
        }
    )

    private fun launchApp(context: Context) = AutomationStep(
        name = "Launch PickMe",
        waitCondition = { true },
        timeoutMs = 5_000,
        delayAfterMs = 300,
        action = { _, _ ->
            if (AutomationEngine.launchApp(context, PACKAGE)) {
                // Rapidly wait for PickMe to be foreground instead of a fixed 2s.
                awaitForeground()
                StepResult.Success
            } else {
                StepResult.Failure("Failed to launch PickMe")
            }
        }
    )

    /**
     * Polls briefly for PickMe to become the foreground app, so launch/resume
     * proceed the instant the app is up rather than after a fixed delay. The
     * subsequent home-screen step still waits for the interactive UI.
     */
    private suspend fun awaitForeground(timeoutMs: Long = 6000) {
        val service = AutomataAccessibilityService.instance.value ?: return
        ActionExecutor.waitForNode(
            rootProvider = { service.getRootNode() },
            timeoutMs = timeoutMs
        ) { it.packageName?.toString() == PACKAGE }
    }

    private fun waitForHomeScreen() = AutomationStep(
        name = "Wait for PickMe home screen",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 10_000,
        delayAfterMs = 500,
        action = { _, _ ->
            Log.i(TAG, "PickMe home screen detected")
            StepResult.Success
        }
    )

    /**
     * Fail fast with a clear message if PickMe is set to Sinhala or Tamil.
     * The engine reads screens with ML Kit's Latin OCR, which cannot decode
     * those scripts, so every downstream text hook would miss. A generic
     * "opening search failed" leaves the user guessing; this names the cause.
     * Detection is best-effort (PickMe is Flutter with a sparse tree), so a
     * clean result only means "no proof of non-English", never a guarantee.
     */
    private fun checkAppLanguage() = AutomationStep(
        name = "Check PickMe language",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 5_000,
        action = { root, _ ->
            if (SystemDialogs.isNonEnglishUi(root)) {
                Log.w(TAG, "PickMe appears to be in Sinhala/Tamil")
                StepResult.Failure("NON_ENGLISH_UI:PickMe")
            } else {
                StepResult.Skip("Language check passed")
            }
        }
    )

    /**
     * Dismisses the "rate your last trip" popup that PickMe sometimes shows on
     * launch after a completed ride.
     *
     * PickMe is a Flutter app, so the popup's "Skip" button is NOT exposed in the
     * accessibility tree — node lookups return null and the popup never gets
     * dismissed. We therefore locate "Skip" via OCR and tap by coordinates, the
     * same approach the rest of this script uses. A rating-context check guards
     * against a stray "Skip" label on another screen triggering an unwanted tap.
     *
     * The popup is fetched shortly after launch, so we poll briefly to catch it
     * if it hasn't rendered yet, breaking as soon as the rating context appears.
     */
    private fun dismissRatePreviousRidePopup() = AutomationStep(
        name = "Dismiss rate previous ride popup",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 6_000,
        delayBeforeMs = 300,
        delayAfterMs = 300,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Skip("No accessibility service")

            fun isRatingContext(text: String): Boolean {
                val t = text.lowercase()
                return t.contains("rate") || t.contains("how was") ||
                    t.contains("your trip") || t.contains("your ride") ||
                    t.contains("how would you rate") || t.contains("rate your") ||
                    t.contains("tip your") || t.contains("feedback")
            }

            // A screen that proves no rate popup is (or will be) showing, so we
            // can skip instantly instead of polling for one that isn't coming.
            fun noRatePopupPossible(text: String): Boolean {
                val t = text.lowercase()
                return t.contains("where are you going") ||
                    t.contains("location update failed") ||
                    (t.contains("pickup") && t.contains("drop"))
            }

            // Poll briefly for the rating popup to appear, but bail the moment
            // either the popup shows OR a definitive non-rating screen shows.
            var ocr = ScreenReader.captureAndRead(service)
            var attempts = 0
            while ((ocr == null ||
                    (!isRatingContext(ocr.fullText) && !noRatePopupPossible(ocr.fullText))) &&
                attempts < 2
            ) {
                kotlinx.coroutines.delay(400)
                ocr = ScreenReader.captureAndRead(service)
                attempts++
            }

            if (ocr == null) {
                return@AutomationStep StepResult.Skip("Could not capture screen")
            }
            if (!isRatingContext(ocr.fullText)) {
                return@AutomationStep StepResult.Skip("No rating popup visible")
            }

            SecureLog.verbose(TAG, "Rating popup OCR: ${ocr.fullText.take(300)}")

            // Find the "Skip" button via OCR and tap it by coordinates.
            val skipBlock = ScreenReader.findTextBlocks(ocr, "Skip")
                .firstOrNull { it.bounds != null }
            if (skipBlock?.bounds != null) {
                val b = skipBlock.bounds!!
                Log.i(TAG, "Rating popup detected, tapping 'Skip' at (${b.centerX()}, ${b.centerY()})")
                ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                kotlinx.coroutines.delay(500)
                return@AutomationStep StepResult.Success
            }

            // Fallback: some builds may expose the button as a node.
            val skipNode = NodeFinder.findByText(root, "Skip", exact = true)
                ?: NodeFinder.findByText(root, "SKIP", exact = true)
            val target = skipNode?.let {
                if (it.isClickable) it else NodeFinder.findClickableParent(it)
            }
            if (target != null && ActionExecutor.click(target)) {
                Log.i(TAG, "Dismissed rate-previous-ride popup via node click")
                return@AutomationStep StepResult.Success
            }

            StepResult.Skip("Rating context present but no Skip button found")
        }
    )

    /**
     * Detects if PickMe is showing a first-time setup screen (language selection,
     * registration, permissions) and fails with a clear message.
     */
    private fun checkAppSetupComplete() = AutomationStep(
        name = "Check PickMe setup",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 5_000,
        action = { _, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Skip("No accessibility service")

            val ocr = ScreenReader.captureAndRead(service)
            if (ocr == null) {
                return@AutomationStep StepResult.Skip("Could not capture screen")
            }

            val text = ocr.fullText.lowercase()
            SecureLog.verbose(TAG, "Setup check OCR: ${ocr.fullText.take(300)}")

            val isSetupScreen = text.contains("select your language") ||
                    text.contains("choose your language") ||
                    text.contains("select language") ||
                    text.contains("enter your mobile") ||
                    text.contains("enter your phone") ||
                    text.contains("enter phone number") ||
                    text.contains("sign up") ||
                    text.contains("create account") ||
                    text.contains("register") ||
                    text.contains("verify your") ||
                    text.contains("verification code") ||
                    text.contains("enter otp") ||
                    text.contains("welcome to pickme")

            if (isSetupScreen) {
                Log.w(TAG, "PickMe setup/registration screen detected")
                return@AutomationStep StepResult.Failure(
                    "PickMe is not set up. Please open PickMe, complete the registration, and try again."
                )
            }

            StepResult.Skip("App setup OK")
        }
    )

    /**
     * Detects if PickMe is showing the "rides is currently not available" screen.
     * Recovery escalates: first try tapping the back arrow on the popup (cheap —
     * dismisses the dialog and leaves the app warm). If the popup persists,
     * force-close and relaunch. Often a transient state, so retries are generous.
     */
    private fun handleRidesUnavailable(context: Context) = AutomationStep(
        name = "Check rides availability",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 5_000,
        delayAfterMs = 2000,
        maxRetries = 4,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Skip("No accessibility service")

            val ocr = ScreenReader.captureAndRead(service)
            if (ocr == null) {
                return@AutomationStep StepResult.Skip("Could not capture screen")
            }

            if (!isRidesUnavailableText(ocr.fullText)) {
                return@AutomationStep StepResult.Skip("Rides available")
            }
            SecureLog.verbose(TAG, "Rides unavailable OCR: ${ocr.fullText.take(300)}")
            Log.w(TAG, "PickMe showing 'rides not available' — attempting recovery")

            // Step 1 — try the popup's back arrow (accessibility node or system back).
            val backNode = NodeFinder.findByContentDescription(root, "Back")
                ?: NodeFinder.findByContentDescription(root, "Navigate up")
            val tappedBack = if (backNode != null) {
                Log.i(TAG, "Tapping back arrow node on popup")
                ActionExecutor.click(backNode)
            } else {
                Log.i(TAG, "No back-arrow node found, pressing system back")
                ActionExecutor.pressBack(service)
                true
            }

            if (tappedBack) {
                kotlinx.coroutines.delay(1500)
                val followUpRoot = service.getRootNode()
                val stillInPickMe = followUpRoot?.packageName?.toString() == PACKAGE
                val followUpOcr = if (stillInPickMe) ScreenReader.captureAndRead(service) else null
                val stillUnavailable = followUpOcr?.let { isRidesUnavailableText(it.fullText) } ?: true

                if (stillInPickMe && !stillUnavailable) {
                    Log.i(TAG, "Popup dismissed via back — re-checking on next retry")
                    return@AutomationStep StepResult.Retry("Popup dismissed, re-checking state")
                }
            }

            // Step 2 — force-close and relaunch.
            Log.w(TAG, "Back didn't resolve — force-closing and relaunching")
            AutomationEngine.forceCloseApp(context, PACKAGE)
            kotlinx.coroutines.delay(1500)
            AutomationEngine.launchApp(context, PACKAGE)
            awaitForeground()
            StepResult.Retry("Rides not available, relaunched app")
        }
    )

    private fun isRidesUnavailableText(raw: String): Boolean {
        val text = raw.lowercase()
        return (text.contains("rides") && text.contains("not available")) ||
            text.contains("currently unavailable") ||
            text.contains("currently not available") ||
            text.contains("service is not available") ||
            text.contains("service unavailable") ||
            text.contains("no rides available")
    }

    /**
     * Check if PickMe shows a location error (e.g., "location update failed").
     * If location is off, open Settings, toggle it on, then relaunch PickMe.
     */
    private fun checkAndEnableLocation(context: Context) = AutomationStep(
        name = "Check location services",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 25_000,
        delayAfterMs = 2000,
        maxRetries = 1,
        action = { _, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            val ocr = ScreenReader.captureAndRead(service)
            if (ocr == null) {
                return@AutomationStep StepResult.Skip("Could not capture screen")
            }

            SecureLog.verbose(TAG, "Location check OCR: ${ocr.fullText.take(300)}")

            // Check for location error messages
            val hasLocationError = ocr.fullText.contains("location update failed", true) ||
                    ocr.fullText.contains("location service", true) ||
                    ocr.fullText.contains("turn on location", true) ||
                    ocr.fullText.contains("enable location", true) ||
                    ocr.fullText.contains("location is off", true) ||
                    ocr.fullText.contains("location disabled", true)

            if (!hasLocationError) {
                Log.i(TAG, "No location error detected, proceeding")
                return@AutomationStep StepResult.Skip("Location OK")
            }

            Log.i(TAG, "Location error detected! Opening location settings...")

            // Open Android location settings
            val intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)

            // Rapidly wait for the settings screen's toggle instead of a fixed
            // 2s. The location toggle is a real node (Settings is native), so we
            // can poll the tree and act the instant it renders.
            val toggleNode = ActionExecutor.waitForNode(
                rootProvider = { service.getRootNode() },
                timeoutMs = 5000
            ) { node ->
                node.className?.toString()?.let { it.contains("Switch") || it.contains("Toggle") } == true
            }

            run {
                if (toggleNode != null) {
                    val isChecked = toggleNode.isChecked
                    Log.i(TAG, "Found location toggle, checked=$isChecked")
                    if (!isChecked) {
                        ActionExecutor.click(toggleNode)
                        Log.i(TAG, "Toggled location ON via accessibility")
                        // Rapidly confirm it flipped on instead of a fixed 1.5s.
                        ActionExecutor.waitForNode(
                            rootProvider = { service.getRootNode() },
                            timeoutMs = 3000
                        ) { n ->
                            n.className?.toString()?.contains("Switch") == true && n.isChecked
                        }
                    } else {
                        Log.i(TAG, "Location toggle already ON")
                    }
                } else {
                    // OCR fallback: find "Off" text and tap it, or find the toggle area
                    val settingsOcr = ScreenReader.captureAndRead(service)
                    if (settingsOcr != null) {
                        SecureLog.verbose(TAG, "Location settings OCR: ${settingsOcr.fullText.take(300)}")

                        // Look for "Off" or "Use location" toggle area
                        val offBlocks = ScreenReader.findTextBlocks(settingsOcr, "Off")
                            .ifEmpty { ScreenReader.findTextBlocks(settingsOcr, "OFF") }
                        val useLocationBlocks = ScreenReader.findTextBlocks(settingsOcr, "Use location")

                        val targetBlock = offBlocks.firstOrNull() ?: useLocationBlocks.firstOrNull()
                        if (targetBlock?.bounds != null) {
                            val b = targetBlock.bounds!!
                            Log.i(TAG, "Tapping location toggle via OCR: '${targetBlock.text}' at (${b.centerX()}, ${b.centerY()})")
                            ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                            kotlinx.coroutines.delay(1500)

                            // Handle confirmation dialog if it appears (e.g., "Google may collect location data")
                            val dialogRoot = service.getRootNode()
                            if (dialogRoot != null) {
                                val agreeNode = NodeFinder.findByText(dialogRoot, "Agree")
                                    ?: NodeFinder.findByText(dialogRoot, "OK")
                                    ?: NodeFinder.findByText(dialogRoot, "AGREE")
                                if (agreeNode != null) {
                                    Log.i(TAG, "Tapping confirmation dialog: ${agreeNode.text}")
                                    ActionExecutor.click(agreeNode)
                                    kotlinx.coroutines.delay(1000)
                                }
                            }
                        }
                    }
                }
            }

            // Go back and relaunch PickMe
            Log.i(TAG, "Returning to PickMe after enabling location")
            ActionExecutor.pressBack(service)
            kotlinx.coroutines.delay(500)
            ActionExecutor.pressBack(service)
            kotlinx.coroutines.delay(500)
            AutomationEngine.launchApp(context, PACKAGE)
            // Rapidly wait for PickMe to be foreground instead of a fixed 3s.
            ActionExecutor.waitForNode(
                rootProvider = { service.getRootNode() },
                timeoutMs = 6000
            ) { it.packageName?.toString() == PACKAGE }

            // After relaunch PickMe re-checks location and keeps its
            // "location off" popup up for a couple of seconds before clearing
            // it and loading the map/search. Poll until the home screen is
            // genuinely ready (search bar present, error gone) so the next
            // steps don't try to enter the pickup on a not-ready screen.
            val homeReady = awaitPickMeHomeReady(service, timeoutMs = 12000)
            if (!homeReady) {
                Log.w(TAG, "PickMe home not ready after enabling location")
                return@AutomationStep StepResult.Failure("Could not enable location services")
            }

            Log.i(TAG, "Location enabled and PickMe home ready")
            StepResult.Success
        }
    )

    /**
     * Polls OCR until PickMe's home screen is ready to use after a location
     * relaunch: the search bar is showing and the "location off" popup has
     * cleared. Returns false on timeout (location likely still off).
     */
    private suspend fun awaitPickMeHomeReady(
        service: AutomataAccessibilityService,
        timeoutMs: Long
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                val text = ocr.fullText.lowercase()
                val hasError = text.contains("location update failed") ||
                    text.contains("location is off") ||
                    text.contains("location disabled")
                val ready = text.contains("where are you going") ||
                    (text.contains("pickup") && text.contains("drop"))
                if (ready && !hasError) return true
            }
            kotlinx.coroutines.delay(300)
        }
        return false
    }

    /**
     * Step 1: Tap "Where are you going?" on the home screen.
     * After tap, the PICKUP/DROP screen should appear (detected by "PICKUP" or "DROP" in OCR).
     */
    private fun tapSearchBar() = AutomationStep(
        name = "Tap search bar on home screen",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 15_000,
        delayAfterMs = 500,
        maxRetries = 3,
        action = { _, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // OCR to find "Where are you going?" on home screen
            val ocr = ScreenReader.captureAndRead(service)
            var tapY = 1163f
            if (ocr != null) {
                // Handle PickMe's in-app "location update failed" popup
                // This popup has "Cancel" and "Setting" buttons and covers the search bar
                val text = ocr.fullText.lowercase()
                if (text.contains("location update failed") || text.contains("location") && text.contains("setting")) {
                    val settingBlock = ScreenReader.findTextBlocks(ocr, "Setting")
                        .firstOrNull()
                    if (settingBlock?.bounds != null) {
                        val b = settingBlock.bounds!!
                        Log.i(TAG, "Location popup detected, tapping 'Setting' at (${b.centerX()}, ${b.centerY()})")
                        ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                        kotlinx.coroutines.delay(2000)

                        // Now in Android location settings — find and tap the toggle
                        val settingsRoot = service.getRootNode()
                        if (settingsRoot != null) {
                            val toggleNode = NodeFinder.findAllNodesRecursive(settingsRoot) { node ->
                                node.className?.toString()?.contains("Switch") == true ||
                                node.className?.toString()?.contains("Toggle") == true
                            }.firstOrNull()
                            if (toggleNode != null && !toggleNode.isChecked) {
                                ActionExecutor.click(toggleNode)
                                Log.i(TAG, "Toggled location ON from search bar step")
                                kotlinx.coroutines.delay(1500)
                            }
                        }

                        // Return to PickMe
                        ActionExecutor.pressBack(service)
                        kotlinx.coroutines.delay(500)
                        ActionExecutor.pressBack(service)
                        kotlinx.coroutines.delay(500)
                        AutomationEngine.launchApp(service, PACKAGE)
                        awaitForeground()
                        return@AutomationStep StepResult.Retry("Enabled location from popup, retrying")
                    }
                }

                // Check if we're already on the PICKUP/DROP screen
                if (ocr.fullText.contains("PICKUP", ignoreCase = false) &&
                    ocr.fullText.contains("DROP", ignoreCase = false)) {
                    Log.i(TAG, "Already on PICKUP/DROP screen, skipping tap")
                    return@AutomationStep StepResult.Success
                }

                val blocks = ScreenReader.findTextBlocks(ocr, "Where are you going")
                if (blocks.isNotEmpty() && blocks.first().bounds != null) {
                    tapY = blocks.first().bounds!!.centerY().toFloat()
                    Log.i(TAG, "Found search bar via OCR at Y=$tapY")
                }
            }

            Log.i(TAG, "Tapping search bar at (${screenCenterX(service)}, $tapY)")
            ActionExecutor.tapAtCoordinates(service, screenCenterX(service), tapY)

            // Poll for PICKUP/DROP screen instead of fixed delay
            val pollStart = System.currentTimeMillis()
            while (System.currentTimeMillis() - pollStart < 3000) {
                val newOcr = ScreenReader.captureAndRead(service)
                if (newOcr != null) {
                    if (newOcr.fullText.contains("PICKUP", ignoreCase = false) ||
                        newOcr.fullText.contains("DROP", ignoreCase = false)) {
                        Log.i(TAG, "PICKUP/DROP screen opened after ${System.currentTimeMillis() - pollStart}ms")
                        return@AutomationStep StepResult.Success
                    }
                }
                kotlinx.coroutines.delay(300)
            }

            StepResult.Retry("PICKUP/DROP screen not detected after tap")
        }
    )

    /**
     * Tap the PICKUP field (first editable), clear "Your Location", enter pickup address.
     * On the PICKUP/DROP screen, PICKUP is the first editable field.
     */
    private fun tapPickupFieldAndEnterAddress(pickupAddress: String) = AutomationStep(
        name = "Enter pickup address",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 15_000,
        delayAfterMs = 500,
        maxRetries = 4,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // Tap the PICKUP field area via OCR
            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                val pickupBlocks = ScreenReader.findTextBlocks(ocr, "PICKUP")
                val yourLocationBlocks = ScreenReader.findTextBlocks(ocr, "Your Location")

                if (pickupBlocks.isNotEmpty() && pickupBlocks.first().bounds != null) {
                    val b = pickupBlocks.first().bounds!!
                    Log.i(TAG, "Tapping PICKUP field at (${screenCenterX(service)}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, screenCenterX(service), b.centerY().toFloat())
                    kotlinx.coroutines.delay(800)
                } else if (yourLocationBlocks.isNotEmpty() && yourLocationBlocks.first().bounds != null) {
                    val b = yourLocationBlocks.first().bounds!!
                    Log.i(TAG, "Tapping 'Your Location' at (${b.centerX()}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                    kotlinx.coroutines.delay(800)
                }
            }

            // Find the PICKUP field (first editable field)
            val freshRoot = AutomataAccessibilityService.instance.value?.getRootNode() ?: root
            val allEditFields = NodeFinder.findAllNodesRecursive(freshRoot) { it.isEditable }
            Log.i(TAG, "Found ${allEditFields.size} editable field(s) for pickup")

            val pickupField = allEditFields.firstOrNull()
            if (pickupField != null) {
                val fieldText = pickupField.text?.toString() ?: ""
                SecureLog.verbose(TAG, "Pickup field text: '$fieldText'")
                pickupField.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS)
                ActionExecutor.clearText(pickupField)
                if (ActionExecutor.setText(pickupField, pickupAddress)) {
                    SecureLog.verbose(TAG, "Pickup address set: $pickupAddress")
                    // Poll for search suggestions instead of fixed delay
                    val pollStart = System.currentTimeMillis()
                    val skipTexts = setOf("PICKUP", "DROP", "Saved", "Saved addresses", "Set location", "Set location on map",
                        "Book for", "One way", "Return trip", "Your Location", "Where are you going")
                    while (System.currentTimeMillis() - pollStart < 2500) {
                        val pollOcr = ScreenReader.captureAndRead(service)
                        val fieldsBottom = ScreenReader.inputFieldsBottom(service.getRootNode())
                        if (pollOcr != null &&
                            ScreenReader.hasSearchSuggestions(service, pollOcr, skipTexts, fieldsBottom)) {
                            Log.i(TAG, "Pickup suggestions appeared after ${System.currentTimeMillis() - pollStart}ms")
                            break
                        }
                        kotlinx.coroutines.delay(300)
                    }
                    return@AutomationStep StepResult.Success
                }
            }

            StepResult.Retry("Could not enter pickup address")
        }
    )

    /**
     * Select pickup search result from the list.
     */
    private fun selectPickupSearchResult(pickupAddress: String) = AutomationStep(
        name = "Select pickup result",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 10_000,
        delayAfterMs = 1000,
        maxRetries = 4,
        action = { _, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // Brief pause for the most relevant result to settle at the top
            kotlinx.coroutines.delay(50)

            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                SecureLog.verbose(TAG, "Pickup search results OCR: ${ocr.fullText.take(400)}")

                val skipTexts = setOf("PICKUP", "DROP", "Saved", "Saved addresses", "Set location", "Set location on map",
                    "Book for", "One way", "Return trip", "Skip", "Done", "GIF",
                    "English", "Your Location", "Where are you going")
                val fieldsBottom = ScreenReader.inputFieldsBottom(service.getRootNode())
                val resultCandidates = ScreenReader.searchResultCandidates(service, ocr, skipTexts, fieldsBottom)

                val isPlusCodePickup = isPlusCode(pickupAddress)

                // For Plus Codes, skip word matching — the resolved address won't match
                if (!isPlusCodePickup) {
                    val pickupWords = pickupAddress.split(" ").filter { it.length > 2 }
                    for (word in pickupWords) {
                        val match = resultCandidates.find { it.text.contains(word, ignoreCase = true) }
                        if (match?.bounds != null) {
                            val b = match.bounds!!
                            SecureLog.verbose(TAG, "Tapping pickup result matching '$word': '${match.text}' at (${screenCenterX(service)}, ${b.centerY()})")
                            ActionExecutor.tapAtCoordinates(service, screenCenterX(service), b.centerY().toFloat())
                            return@AutomationStep StepResult.Success
                        }
                    }
                }

                // Tap the first result — handles Plus Codes and short addresses
                val firstResult = resultCandidates.firstOrNull()
                if (firstResult?.bounds != null) {
                    val b = firstResult.bounds!!
                    SecureLog.verbose(TAG, "Tapping first pickup result (plusCode=$isPlusCodePickup): '${firstResult.text}' at (${screenCenterX(service)}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, screenCenterX(service), b.centerY().toFloat())
                    return@AutomationStep StepResult.Success
                }
            }

            StepResult.Retry("No pickup search results found")
        }
    )

    /**
     * Step 2: On the PICKUP/DROP screen, tap the DROP field and enter destination.
     * The DROP field shows "Where are you going?" as placeholder.
     * After tapping, the keyboard should be active. We try accessibility setText first,
     * then fall back to tapping individual keyboard characters.
     */
    private fun tapDropFieldAndEnterDestination(destination: String) = AutomationStep(
        name = "Enter destination in DROP field",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 15_000,
        delayAfterMs = 500,
        maxRetries = 4,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // First, find and tap the DROP field via OCR
            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                SecureLog.verbose(TAG, "PICKUP/DROP screen: ${ocr.fullText.take(300)}")

                // Find "DROP" text or "Where are you going?" text on this screen
                val dropBlocks = ScreenReader.findTextBlocks(ocr, "DROP")
                val whereBlocks = ScreenReader.findTextBlocks(ocr, "Where are you going")

                // Tap the DROP field area — it's next to the "DROP" label
                if (dropBlocks.isNotEmpty() && dropBlocks.first().bounds != null) {
                    val dropBounds = dropBlocks.first().bounds!!
                    // The "Where are you going?" input is to the right of "DROP" label
                    // Tap at center X of screen, at the DROP label's Y
                    val tapY = dropBounds.centerY().toFloat()
                    Log.i(TAG, "Tapping DROP field at (${screenCenterX(service)}, $tapY)")
                    ActionExecutor.tapAtCoordinates(service, screenCenterX(service), tapY)
                    kotlinx.coroutines.delay(800)
                } else if (whereBlocks.isNotEmpty() && whereBlocks.first().bounds != null) {
                    val b = whereBlocks.first().bounds!!
                    Log.i(TAG, "Tapping 'Where are you going?' at (${b.centerX()}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                    kotlinx.coroutines.delay(800)
                }
            }

            // Find ALL editable fields — PICKUP is first, DROP is second
            val freshRoot = AutomataAccessibilityService.instance.value?.getRootNode() ?: root
            val allEditFields = NodeFinder.findAllNodesRecursive(freshRoot) { it.isEditable }
            Log.i(TAG, "Found ${allEditFields.size} editable field(s)")

            // We want the DROP field (second editable), not PICKUP (first)
            // The DROP field should be empty or have placeholder text
            val dropField = if (allEditFields.size >= 2) {
                Log.i(TAG, "Using second editable field (DROP)")
                allEditFields[1]
            } else if (allEditFields.size == 1) {
                // Only one field — check if it's empty (DROP) or filled (PICKUP)
                val field = allEditFields[0]
                val fieldText = field.text?.toString() ?: ""
                Log.i(TAG, "Only one editable field, text='$fieldText'")
                field
            } else {
                null
            }

            if (dropField != null) {
                Log.i(TAG, "Setting destination on DROP field")
                ActionExecutor.clearText(dropField)
                if (ActionExecutor.setText(dropField, destination)) {
                    Log.i(TAG, "Destination text set successfully")
                    // Poll for search suggestions instead of fixed delay.
                    // Require >=2 candidate blocks so a lingering saved-shortcut
                    // row doesn't trick us into exiting before real results render.
                    val pollStart = System.currentTimeMillis()
                    val skipTexts = setOf("PICKUP", "DROP", "Saved", "Saved addresses", "Set location", "Set location on map",
                        "Book for", "One way", "Return trip", "Your Location", "Where are you going",
                        "Home", "Work", "Office", "Recent", "Favourites", "Favorites", "My places")
                    while (System.currentTimeMillis() - pollStart < 2500) {
                        val pollOcr = ScreenReader.captureAndRead(service)
                        if (pollOcr != null) {
                            val fieldsBottom = ScreenReader.inputFieldsBottom(service.getRootNode())
                            val candidates = ScreenReader
                                .searchResultCandidates(service, pollOcr, skipTexts, fieldsBottom).size
                            if (candidates >= 2) {
                                Log.i(TAG, "Destination suggestions appeared after ${System.currentTimeMillis() - pollStart}ms ($candidates candidates)")
                                break
                            }
                        }
                        kotlinx.coroutines.delay(300)
                    }
                    return@AutomationStep StepResult.Success
                }
            }

            Log.w(TAG, "No suitable editable field found for DROP")
            StepResult.Retry("Could not enter destination text")
        }
    )

    /**
     * Step 3: Select the first search result matching the destination.
     */
    private fun selectSearchResult(destination: String) = AutomationStep(
        name = "Select search result",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 10_000,
        delayAfterMs = 1500,
        maxRetries = 4,
        action = { _, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // Let the suggestion list settle — long destinations take longer to
            // populate, and the topmost row is usually the most relevant.
            kotlinx.coroutines.delay(600)
            Log.i(TAG, "Looking for search results via OCR...")

            // Use OCR to find the search result and tap it via coordinates
            // (accessibility clicks don't work reliably in Flutter)
            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                SecureLog.verbose(TAG, "Search results OCR: ${ocr.fullText.take(400)}")

                // Filter to blocks in the results area (below DROP field, above keyboard)
                // Skip UI elements like PICKUP, DROP, Saved, Set location, keyboard keys,
                // plus saved-location shortcut labels so we don't tap Home/Work rows.
                val skipTexts = setOf("PICKUP", "DROP", "Saved", "Saved addresses", "Set location", "Set location on map",
                    "Book for", "One way", "Return trip", "Skip", "Done", "GIF",
                    "English", "Your Location", "Where are you going",
                    "Home", "Work", "Office", "Recent", "Favourites", "Favorites", "My places")
                // Anchor the results band to the bottom of the DROP field so
                // suggestions just under it are not clipped on short screens.
                val fieldsBottom = ScreenReader.inputFieldsBottom(service.getRootNode())
                val resultCandidates = ScreenReader.searchResultCandidates(service, ocr, skipTexts, fieldsBottom)

                // Always tap the topmost result — PickMe ranks the most relevant match
                // at the top, and word-matching against a long destination was tapping
                // saved shortcuts / stale rows that happened to share a word.
                val firstResult = resultCandidates.firstOrNull()
                if (firstResult?.bounds != null) {
                    val b = firstResult.bounds!!
                    SecureLog.verbose(TAG, "Tapping topmost result: '${firstResult.text}' at (${screenCenterX(service)}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, screenCenterX(service), b.centerY().toFloat())
                    return@AutomationStep StepResult.Success
                }
            }

            StepResult.Retry("No search results found")
        }
    )

    /**
     * Step 4: Wait for ride options panel (map view with vehicle types + prices).
     */
    private fun waitForRideOptions() = AutomationStep(
        name = "Wait for ride options",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 30_000,
        maxRetries = 15,
        action = { _, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                SecureLog.verbose(TAG, "Checking for ride options: ${ocr.fullText.take(400)}")

                val pricePattern = Regex("""(?:Rs\.?|LKR)\s*(\d[\d,.]*)""", RegexOption.IGNORE_CASE)
                val hasPrice = pricePattern.containsMatchIn(ocr.fullText)
                val hasVehicle = ocr.fullText.contains("Bike", ignoreCase = true) ||
                        ocr.fullText.contains("Tuk", ignoreCase = true) ||
                        ocr.fullText.contains("Car", ignoreCase = true) ||
                        ocr.fullText.contains("Mini", ignoreCase = true) ||
                        ocr.fullText.contains("Nano", ignoreCase = true)
                val hasBookButton = ocr.fullText.contains("Book", ignoreCase = true)

                if (hasPrice || (hasVehicle && hasBookButton)) {
                    // Stability check: take a second read and confirm prices match
                    val firstPrices = pricePattern.findAll(ocr.fullText).map { it.groupValues[1] }.toList()
                    kotlinx.coroutines.delay(300)
                    val ocr2 = ScreenReader.captureAndRead(service)
                    if (ocr2 != null) {
                        val secondPrices = pricePattern.findAll(ocr2.fullText).map { it.groupValues[1] }.toList()
                        if (firstPrices == secondPrices) {
                            SecureLog.i(TAG, "Ride options stable! Prices match across two reads: $firstPrices")
                            return@AutomationStep StepResult.Success
                        }
                        SecureLog.i(TAG, "Prices changed between reads ($firstPrices → $secondPrices), waiting to stabilize")
                        return@AutomationStep StepResult.Retry("Prices still loading")
                    }
                    // Second read failed, trust first
                    Log.i(TAG, "Ride options screen detected (single read)")
                    return@AutomationStep StepResult.Success
                }

                Log.i(TAG, "Not ride options. hasPrice=$hasPrice hasVehicle=$hasVehicle hasBook=$hasBookButton")
            }

            StepResult.Retry("Ride options not visible yet")
        }
    )

    /**
     * Navigate to ride options screen for booking.
     * If already on ride options (prices + vehicle types visible), skip.
     * If on home screen (after force-close), navigate: tap search → enter pickup → enter destination → select result → wait for ride options.
     */
    private fun ensureOnRideOptionsScreen(destination: String, pickupAddress: String) = AutomationStep(
        name = "Navigate to ride options",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 45_000,
        maxRetries = 2,
        delayAfterMs = 1500,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // Check if already on ride options screen
            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                val hasPrice = ocr.fullText.contains("Rs", true) || ocr.fullText.contains("LKR", true)
                val hasVehicle = ocr.fullText.contains("Bike", true) ||
                        ocr.fullText.contains("Tuk", true) ||
                        ocr.fullText.contains("Car", true) ||
                        ocr.fullText.contains("Mini", true)
                val hasBookButton = ocr.fullText.contains("Book", true)
                if (hasPrice || (hasVehicle && hasBookButton)) {
                    Log.i(TAG, "Already on ride options screen")
                    return@AutomationStep StepResult.Success
                }
                Log.i(TAG, "Not on ride options, navigating from home screen...")
                SecureLog.verbose(TAG, "Current screen: ${ocr.fullText.take(200)}")
            }

            // Step 1: Tap "Where are you going?" search bar
            var searchTapY = 1163f
            if (ocr != null) {
                // Check if already on PICKUP/DROP screen
                if (ocr.fullText.contains("PICKUP", ignoreCase = false) &&
                    ocr.fullText.contains("DROP", ignoreCase = false)) {
                    Log.i(TAG, "Already on PICKUP/DROP screen, skipping search bar tap")
                } else {
                    val blocks = ScreenReader.findTextBlocks(ocr, "Where are you going")
                    if (blocks.isNotEmpty() && blocks.first().bounds != null) {
                        searchTapY = blocks.first().bounds!!.centerY().toFloat()
                    }
                    Log.i(TAG, "Tapping search bar at (${screenCenterX(service)}, $searchTapY)")
                    ActionExecutor.tapAtCoordinates(service, screenCenterX(service), searchTapY)
                    kotlinx.coroutines.delay(2000)
                }
            } else {
                ActionExecutor.tapAtCoordinates(service, screenCenterX(service), searchTapY)
                kotlinx.coroutines.delay(2000)
            }

            // Step 2: Enter pickup address if provided
            if (pickupAddress.isNotBlank()) {
                val freshRoot1 = service.getRootNode() ?: root
                val pickupOcr = ScreenReader.captureAndRead(service)
                if (pickupOcr != null) {
                    val pickupBlocks = ScreenReader.findTextBlocks(pickupOcr, "PICKUP")
                    val yourLocBlocks = ScreenReader.findTextBlocks(pickupOcr, "Your Location")
                    if (pickupBlocks.isNotEmpty() && pickupBlocks.first().bounds != null) {
                        val b = pickupBlocks.first().bounds!!
                        ActionExecutor.tapAtCoordinates(service, screenCenterX(service), b.centerY().toFloat())
                        kotlinx.coroutines.delay(800)
                    } else if (yourLocBlocks.isNotEmpty() && yourLocBlocks.first().bounds != null) {
                        val b = yourLocBlocks.first().bounds!!
                        ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                        kotlinx.coroutines.delay(800)
                    }
                }

                val fields1 = NodeFinder.findAllNodesRecursive(freshRoot1) { it.isEditable }
                val pickupField = fields1.firstOrNull()
                if (pickupField != null) {
                    SecureLog.verbose(TAG, "Entering pickup: $pickupAddress")
                    pickupField.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS)
                    ActionExecutor.clearText(pickupField)
                    ActionExecutor.setText(pickupField, pickupAddress)
                    kotlinx.coroutines.delay(2000)

                    // Select pickup result
                    val pickupResultOcr = ScreenReader.captureAndRead(service)
                    if (pickupResultOcr != null) {
                        val pickupWords = pickupAddress.split(" ").filter { it.length > 2 }
                        val skipTexts = setOf("PICKUP", "DROP", "Saved", "Saved addresses", "Set location", "Set location on map",
                            "Book for", "One way", "Return trip", "Your Location", "Where are you going")
                        val fieldsBottom = ScreenReader.inputFieldsBottom(service.getRootNode())
                        val candidates = ScreenReader.searchResultCandidates(service, pickupResultOcr, skipTexts, fieldsBottom)

                        val match = pickupWords.firstNotNullOfOrNull { word ->
                            candidates.find { it.text.contains(word, true) }
                        } ?: candidates.firstOrNull()

                        if (match?.bounds != null) {
                            SecureLog.verbose(TAG, "Selecting pickup result: '${match.text}'")
                            ActionExecutor.tapAtCoordinates(service, screenCenterX(service), match.bounds!!.centerY().toFloat())
                            kotlinx.coroutines.delay(3000)
                        }
                    }
                }
            }

            // Step 3: Enter destination in DROP field
            val freshRoot2 = service.getRootNode() ?: root
            // Tap DROP field area first
            val dropOcr = ScreenReader.captureAndRead(service)
            if (dropOcr != null) {
                val dropBlocks = ScreenReader.findTextBlocks(dropOcr, "DROP")
                val whereBlocks = ScreenReader.findTextBlocks(dropOcr, "Where are you going")
                if (dropBlocks.isNotEmpty() && dropBlocks.first().bounds != null) {
                    val b = dropBlocks.first().bounds!!
                    ActionExecutor.tapAtCoordinates(service, screenCenterX(service), b.centerY().toFloat())
                    kotlinx.coroutines.delay(800)
                } else if (whereBlocks.isNotEmpty() && whereBlocks.first().bounds != null) {
                    val b = whereBlocks.first().bounds!!
                    ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                    kotlinx.coroutines.delay(800)
                }
            }

            val fields2 = NodeFinder.findAllNodesRecursive(freshRoot2) { it.isEditable }
            val dropField = if (fields2.size >= 2) {
                fields2[1] // DROP is second field
            } else {
                fields2.firstOrNull()
            }

            if (dropField != null) {
                SecureLog.verbose(TAG, "Entering destination: $destination")
                ActionExecutor.clearText(dropField)
                ActionExecutor.setText(dropField, destination)
                kotlinx.coroutines.delay(2000)
            } else {
                Log.w(TAG, "No editable field found for destination")
                return@AutomationStep StepResult.Retry("No destination field found")
            }

            // Step 4: Select destination result
            val destOcr = ScreenReader.captureAndRead(service)
            if (destOcr != null) {
                SecureLog.verbose(TAG, "Destination results: ${destOcr.fullText.take(400)}")
                val destWords = destination.split(" ").filter { it.length > 2 }
                val skipTexts = setOf("PICKUP", "DROP", "Saved", "Saved addresses", "Set location", "Set location on map",
                    "Book for", "One way", "Return trip", "Your Location", "Where are you going")
                val fieldsBottom = ScreenReader.inputFieldsBottom(service.getRootNode())
                val candidates = ScreenReader.searchResultCandidates(service, destOcr, skipTexts, fieldsBottom)

                val match = destWords.firstNotNullOfOrNull { word ->
                    candidates.find { it.text.contains(word, true) }
                } ?: candidates.firstOrNull()

                if (match?.bounds != null) {
                    SecureLog.verbose(TAG, "Selecting destination result: '${match.text}'")
                    ActionExecutor.tapAtCoordinates(service, screenCenterX(service), match.bounds!!.centerY().toFloat())
                } else {
                    Log.w(TAG, "No destination results found")
                    return@AutomationStep StepResult.Retry("No destination results")
                }
            }

            // Step 5: Wait for ride options to load
            kotlinx.coroutines.delay(4000)
            val finalOcr = ScreenReader.captureAndRead(service)
            if (finalOcr != null) {
                val hasPrice = finalOcr.fullText.contains("Rs", true) || finalOcr.fullText.contains("LKR", true)
                val hasVehicle = finalOcr.fullText.contains("Bike", true) ||
                        finalOcr.fullText.contains("Tuk", true) ||
                        finalOcr.fullText.contains("Car", true) ||
                        finalOcr.fullText.contains("Mini", true)
                val hasBookButton = finalOcr.fullText.contains("Book", true)
                if (hasPrice || (hasVehicle && hasBookButton)) {
                    Log.i(TAG, "Ride options loaded after navigation")
                    return@AutomationStep StepResult.Success
                }
                SecureLog.verbose(TAG, "Final screen: ${finalOcr.fullText.take(200)}")
            }

            StepResult.Retry("Ride options not loaded after navigation")
        }
    )

    /**
     * Step 5: Read price from the ride options screen via OCR.
     * Finds all prices, picks the one closest to the requested ride type.
     */
    private fun readPriceViaOcr(rideType: String) = AutomationStep(
        name = "Read PickMe price ($rideType)",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 30_000,
        maxRetries = 15,
        action = { _, stepContext ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            val ocr = ScreenReader.captureAndRead(service)
            if (ocr == null) {
                return@AutomationStep StepResult.Retry("Failed to capture screenshot")
            }

            SecureLog.verbose(TAG, "Price reading OCR: ${ocr.fullText}")

            // Find all prices on screen using findAll (handles multiple prices per block)
            val pricePattern = Regex("""(?:Rs\.?|LKR)\s*(\d[\d,.]*)""", RegexOption.IGNORE_CASE)
            val allPrices = mutableListOf<Pair<String, Rect?>>()

            for (block in ocr.blocks) {
                // Fix common OCR misreads in price text before matching
                val cleanedText = block.text
                    .replace("l", "1")  // lowercase L → 1
                    .replace("O", "0")  // uppercase O → 0
                    .replace("I", "1")  // uppercase I → 1
                val matches = pricePattern.findAll(cleanedText).toList()
                    .ifEmpty { pricePattern.findAll(block.text).toList() }

                if (matches.size == 1) {
                    // Single price in block — use block bounds directly
                    val rawPrice = ScreenReader.sanitizePrice(matches[0].groupValues[1])
                    val price = normalizePrice(rawPrice)
                    allPrices.add(price to block.bounds)
                    SecureLog.i(TAG, "Found price: Rs $price at ${block.bounds} (raw: '${block.text}')")
                } else if (matches.size > 1 && block.bounds != null) {
                    // Multiple prices in one block — estimate X position for each
                    // based on character offset within the block text
                    val b = block.bounds!!
                    val textLen = cleanedText.length
                    for (m in matches) {
                        val rawPrice = ScreenReader.sanitizePrice(m.groupValues[1])
                        val price = normalizePrice(rawPrice)
                        val charPos = m.range.first
                        val estimatedX = b.left + (charPos.toFloat() / textLen * b.width()).toInt()
                        val estimatedBounds = Rect(estimatedX - 30, b.top, estimatedX + 30, b.bottom)
                        allPrices.add(price to estimatedBounds)
                        SecureLog.i(TAG, "Found price: Rs $price at estimated X=$estimatedX (raw: '${block.text}', charPos=$charPos)")
                    }
                }
            }

            if (allPrices.isEmpty()) {
                val fullMatches = pricePattern.findAll(ocr.fullText).toList()
                for (m in fullMatches) {
                    val rawPrice = ScreenReader.sanitizePrice(m.groupValues[1])
                    val price = normalizePrice(rawPrice)
                    allPrices.add(price to null)
                    SecureLog.i(TAG, "Found price in full text: Rs $price")
                }
            }

            if (allPrices.isNotEmpty()) {
                // Find all ride type labels and their positions.
                // Use word-boundary matching to avoid substring false positives
                // (e.g., "Bike" matching inside "Motorbike" or merged "Tuk Bike" block).
                val rideTypeLabels = listOf("Tuk", "Bike", "Flex", "Car", "Mini", "Nano")
                val wordBoundaryRegex = { word: String -> Regex("""\b${Regex.escape(word)}\b""", RegexOption.IGNORE_CASE) }
                val rideTypePositions = mutableListOf<Triple<String, Int, Int>>() // name, centerX, centerY
                for (rt in rideTypeLabels) {
                    val regex = wordBoundaryRegex(rt)
                    // Find blocks where the ride type appears as a standalone word
                    val matchingBlocks = ocr.blocks.filter { block ->
                        regex.containsMatchIn(block.text) && block.bounds != null
                    }
                    if (matchingBlocks.isNotEmpty()) {
                        // Prefer the block where the text most closely matches just the label
                        // (shortest block text = most precise position)
                        val best = matchingBlocks.minByOrNull { it.text.length }!!
                        val b = best.bounds!!
                        rideTypePositions.add(Triple(rt, b.centerX(), b.centerY()))
                        SecureLog.verbose(TAG, "Ride type '$rt' at X=${b.centerX()}, Y=${b.centerY()} (block: '${best.text}')")
                    }
                }

                // Find the target ride type label position
                val targetLabel = rideTypePositions.find { it.first.equals(rideType, true) }

                // Log all prices with positions for debugging
                for ((p, bounds) in allPrices) {
                    if (bounds != null) {
                        SecureLog.i(TAG, "Price Rs $p at X=${bounds.centerX()}, Y=${bounds.centerY()}")
                    }
                }

                // Strategy: Combined X+Y proximity matching.
                // PickMe layout has prices BELOW their ride type labels, roughly aligned by X.
                // Use weighted distance (X weight=1.0, Y weight=0.5) to find the closest price.
                // Also enforce a max X-distance threshold to avoid matching a completely wrong column.
                val MAX_X_DISTANCE = 200
                val price = if (targetLabel != null) {
                    val targetX = targetLabel.second
                    val targetY = targetLabel.third
                    SecureLog.i(TAG, "Matching price for '$rideType' at X=$targetX, Y=$targetY")

                    // Only consider prices that are BELOW the label (Y > label Y)
                    val pricesBelow = allPrices.filter { (_, bounds) ->
                        bounds != null && bounds.centerY() > targetY
                    }
                    val candidates = pricesBelow.ifEmpty { allPrices.filter { it.second != null } }

                    // Log distances for all candidates
                    for ((p, bounds) in candidates) {
                        if (bounds != null) {
                            val dx = kotlin.math.abs(bounds.centerX() - targetX)
                            val dy = kotlin.math.abs(bounds.centerY() - targetY)
                            SecureLog.i(TAG, "  Candidate Rs $p: dx=$dx, dy=$dy, score=${dx + dy * 0.5}")
                        }
                    }

                    val matched = candidates
                        .filter { (_, bounds) ->
                            bounds != null && kotlin.math.abs(bounds.centerX() - targetX) <= MAX_X_DISTANCE
                        }
                        .minByOrNull { (_, bounds) ->
                            if (bounds != null) {
                                val dx = kotlin.math.abs(bounds.centerX() - targetX)
                                val dy = kotlin.math.abs(bounds.centerY() - targetY)
                                dx + (dy * 0.5).toInt()
                            } else Int.MAX_VALUE
                        }
                    if (matched != null) {
                        val dx = matched.second?.let { kotlin.math.abs(it.centerX() - targetX) }
                        SecureLog.i(TAG, "Proximity match: Rs ${matched.first} at X=${matched.second?.centerX()} (dx=$dx)")
                    } else {
                        Log.w(TAG, "No price within ${MAX_X_DISTANCE}px of '$rideType' label, retrying")
                        return@AutomationStep StepResult.Retry("Price too far from ride type label")
                    }
                    matched.first
                } else {
                    Log.w(TAG, "Ride type '$rideType' NOT found in OCR labels, using first price")
                    allPrices.first().first
                }

                // Extract ETA for the selected ride type using same X-proximity strategy
                val etaPattern = Regex("""(\d+)\s*min""", RegexOption.IGNORE_CASE)
                val allEtas = mutableListOf<Pair<Int, Rect?>>()
                for (block in ocr.blocks) {
                    val etaMatch = etaPattern.find(block.text)
                    if (etaMatch != null) {
                        val minutes = etaMatch.groupValues[1].toIntOrNull()
                        if (minutes != null) {
                            allEtas.add(minutes to block.bounds)
                            SecureLog.i(TAG, "Found ETA: ${minutes} min at ${block.bounds} (raw: '${block.text}')")
                        }
                    }
                }
                if (allEtas.isNotEmpty() && targetLabel != null) {
                    val targetX = targetLabel.second
                    val targetY = targetLabel.third
                    // Prefer ETAs above the label (PickMe shows "In X min" above ride type)
                    val etasAbove = allEtas.filter { (_, bounds) ->
                        bounds != null && bounds.centerY() < targetY
                    }
                    val candidates = etasAbove.ifEmpty { allEtas.filter { it.second != null } }
                    val eta = candidates.minByOrNull { (_, bounds) ->
                        if (bounds != null) kotlin.math.abs(bounds.centerX() - targetX) else Int.MAX_VALUE
                    }?.first
                    if (eta != null) {
                        stepContext.collectedData["pickme_eta"] = eta.toString()
                        SecureLog.i(TAG, "PickMe ETA for $rideType: $eta min (X-proximity)")
                    }
                }

                // Stability check: confirm price with a second read
                kotlinx.coroutines.delay(300)
                val ocr2 = ScreenReader.captureAndRead(service)
                if (ocr2 != null) {
                    val secondPrices = mutableListOf<Pair<String, Rect?>>()
                    for (block in ocr2.blocks) {
                        val cleanedText = block.text
                            .replace("l", "1").replace("O", "0").replace("I", "1")
                        val matches2 = pricePattern.findAll(cleanedText).toList()
                            .ifEmpty { pricePattern.findAll(block.text).toList() }
                        for (m in matches2) {
                            val rp = ScreenReader.sanitizePrice(m.groupValues[1])
                            secondPrices.add(normalizePrice(rp) to block.bounds)
                        }
                    }
                    if (secondPrices.isNotEmpty() && targetLabel != null) {
                        val targetX2 = targetLabel.second
                        val targetY2 = targetLabel.third
                        val pricesBelow2 = secondPrices.filter { (_, bounds) ->
                            bounds != null && bounds.centerY() > targetY2
                        }
                        val candidates2 = pricesBelow2.ifEmpty { secondPrices.filter { it.second != null } }
                        val matched2 = candidates2
                            .filter { (_, bounds) ->
                                bounds != null && kotlin.math.abs(bounds.centerX() - targetX2) <= MAX_X_DISTANCE
                            }
                            .minByOrNull { (_, bounds) ->
                                if (bounds != null) {
                                    val dx = kotlin.math.abs(bounds.centerX() - targetX2)
                                    val dy = kotlin.math.abs(bounds.centerY() - targetY2)
                                    dx + (dy * 0.5).toInt()
                                } else Int.MAX_VALUE
                            }
                        if (matched2 != null && matched2.first != price) {
                            SecureLog.w(TAG, "Price changed between reads: $price → ${matched2.first}, retrying")
                            return@AutomationStep StepResult.Retry("Price unstable")
                        }
                        SecureLog.i(TAG, "Price confirmed stable: Rs $price")
                    }
                }

                SecureLog.i(TAG, "PickMe price for $rideType: Rs $price")
                StepResult.SuccessWithData("pickme_price", price)
            } else {
                Log.w(TAG, "No prices found in OCR")
                StepResult.Retry("Could not extract price")
            }
        }
    )

    /**
     * Tap the ride type label (Tuk, Bike, Flex) on the ride options panel.
     */
    private fun selectRideType(rideType: String): AutomationStep {
        var attempt = 0
        return AutomationStep(
            name = "Select ride type: $rideType",
            waitCondition = { root ->
                root.packageName?.toString() == PACKAGE
            },
            timeoutMs = 10_000,
            delayAfterMs = 1500,
            maxRetries = 3,
            action = { _, _ ->
                val service = AutomataAccessibilityService.instance.value
                    ?: return@AutomationStep StepResult.Failure("No accessibility service")

                // On retries, swipe the ride options panel left to reveal hidden options
                if (attempt > 0) {
                    val metrics = service.resources.displayMetrics
                    val screenW = metrics.widthPixels.toFloat()
                    val screenH = metrics.heightPixels.toFloat()
                    // Ride type labels are roughly at 62% of screen height
                    val swipeY = screenH * 0.62f
                    Log.i(TAG, "Swiping ride panel left-to-start (attempt $attempt)")
                    ActionExecutor.swipe(
                        service,
                        startX = screenW * 0.2f, startY = swipeY,
                        endX = screenW * 0.8f, endY = swipeY,
                        durationMs = 400
                    )
                    kotlinx.coroutines.delay(500)
                }
                attempt++

                val ocr = ScreenReader.captureAndRead(service)
                if (ocr != null) {
                    val rideBlocks = ScreenReader.findTextBlocks(ocr, rideType)
                    if (rideBlocks.isNotEmpty() && rideBlocks.first().bounds != null) {
                        val b = rideBlocks.first().bounds!!
                        Log.i(TAG, "Tapping ride type '$rideType' at (${b.centerX()}, ${b.centerY()})")
                        ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                        return@AutomationStep StepResult.Success
                    }
                }

                StepResult.Retry("Could not find ride type '$rideType'")
            }
        )
    }

    /**
     * Tap the "Book Now" button on the ride options panel.
     */
    private fun tapBookNow() = AutomationStep(
        name = "Tap Book Now",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 12_000,
        delayAfterMs = 500,
        maxRetries = 1,
        action = { _, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // Quick accessibility attempt (instant if the button is a node).
            val bookNode = NodeFinder.findByText(service.getRootNode(), "Book Now")
                ?: NodeFinder.findByText(service.getRootNode(), "Book now")
            if (bookNode != null && ActionExecutor.click(bookNode)) {
                Log.i(TAG, "Tapped 'Book Now' via accessibility")
                return@AutomationStep StepResult.Success
            }

            // OCR path, readiness-gated: PickMe is Flutter, so poll and tap the
            // instant the button renders at a stable position (no early tap on
            // a still-animating button).
            val tapped = ActionExecutor.tapTextWhenReady(
                service = service,
                timeoutMs = 9000
            ) { it.text.contains("Book Now", ignoreCase = true) }

            if (tapped) StepResult.Success
            else StepResult.Retry("Could not find 'Book Now' button")
        }
    )

    /**
     * Cancel a live PickMe request. Handles both states:
     *   pre-accept  → small "Cancel" link on the searching panel.
     *   post-accept → bottom sheet shows "Your driver is on the way" / driver banner.
     *                 Swipe up the panel → Cancel trip → Cancel booking → reason → Submit.
     * Ends with a verify step that force-closes PickMe as a last resort and emits
     * StepResult.Failure("RACE_CANCEL_FAILED_PICKME") if the app is still on a ride
     * in-progress screen.
     */
    fun buildCancelSteps(context: Context): List<AutomationStep> = listOf(
        bringToForeground(context),
        detectCancelState(),
        cancelPreAccept(),
        swipeUpPostAcceptPanel(),
        tapCancelTrip(),
        tapCancelBookingConfirm(),
        tapCancelReason(),
        tapCancelSubmit(),
        verifyCancelledAndFinalize(context)
    )

    private fun bringToForeground(context: Context) = AutomationStep(
        name = "Bring PickMe to foreground",
        waitCondition = { true },
        timeoutMs = 5_000,
        delayAfterMs = 1500,
        action = { _, _ ->
            if (AutomationEngine.bringToForeground(context, PACKAGE)) {
                StepResult.Success
            } else {
                // Fallback — launch may still work even if bringToForeground didn't find the task
                if (AutomationEngine.launchApp(context, PACKAGE)) StepResult.Success
                else StepResult.Failure("Could not bring PickMe to foreground")
            }
        }
    )

    private fun detectCancelState() = AutomationStep(
        name = "Detect PickMe cancel state",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 8_000,
        delayAfterMs = 500,
        maxRetries = 2,
        action = { _, ctx ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")
            val ocr = ScreenReader.captureAndRead(service)
                ?: return@AutomationStep StepResult.Retry("No screen capture")
            val text = ocr.fullText.lowercase()
            val postAccept = text.contains("driver is on the way") ||
                text.contains("your driver") ||
                text.contains("contact driver") ||
                text.contains("arriving") ||
                text.contains("on the way")
            ctx.collectedData["pickme_cancel_state"] = if (postAccept) "post" else "pre"
            Log.i(TAG, "[cancel] PickMe state = ${ctx.collectedData["pickme_cancel_state"]}")
            StepResult.Success
        }
    )

    /** Gate helper: runs the inner action only if cancel state matches. */
    private fun ifCancelState(state: String, step: AutomationStep): AutomationStep =
        AutomationStep(
            name = step.name,
            waitCondition = step.waitCondition,
            timeoutMs = step.timeoutMs,
            delayAfterMs = step.delayAfterMs,
            delayBeforeMs = step.delayBeforeMs,
            maxRetries = step.maxRetries,
            action = { root, ctx ->
                if (ctx.collectedData["pickme_cancel_state"] != state) {
                    StepResult.Skip("Cancel state != $state")
                } else {
                    step.action(root, ctx)
                }
            }
        )

    private fun cancelPreAccept() = ifCancelState("pre", AutomationStep(
        name = "Tap PickMe 'Cancel'",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 10_000,
        delayAfterMs = 1500,
        maxRetries = 4,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            val (screenW, screenH) = ActionExecutor.getScreenSize(service)
            // Top-right region: upper 20% by height, right 25% by width.
            // The pre-accept "Cancel" label lives there in current PickMe builds.
            val topBoundary = screenH * 0.20f
            val rightBoundary = screenW * 0.70f

            fun isCancelText(raw: String): Boolean {
                val t = raw.trim()
                return t.equals("Cancel", ignoreCase = true) ||
                    (t.contains("Cancel", ignoreCase = true) &&
                        !t.contains("trip", ignoreCase = true) &&
                        !t.contains("booking", ignoreCase = true) &&
                        t.length <= 20)
            }

            // ==== Accessibility: text or content-description in the
            // top-right region. Flutter PickMe screens sometimes expose the
            // label via semantics content-description rather than text.
            val textCandidates = NodeFinder.findAllByText(root, "Cancel").toMutableList()
            NodeFinder.findByContentDescription(root, "Cancel")?.let { textCandidates.add(it) }
            val rect = android.graphics.Rect()
            val topRightNode = textCandidates.firstOrNull { candidate ->
                candidate.getBoundsInScreen(rect)
                if (rect.isEmpty) return@firstOrNull false
                val label = candidate.text?.toString() ?: candidate.contentDescription?.toString() ?: ""
                isCancelText(label) &&
                    rect.centerY() <= topBoundary &&
                    rect.centerX() >= rightBoundary
            }
            if (topRightNode != null && ActionExecutor.click(topRightNode)) {
                Log.i(TAG, "[cancel] Tapped PickMe top-right Cancel via accessibility")
                return@AutomationStep StepResult.Success
            }
            // Fall back to any accessibility Cancel match if top-right didn't hit.
            val genericAxNode = textCandidates.firstOrNull { candidate ->
                val label = candidate.text?.toString() ?: candidate.contentDescription?.toString() ?: ""
                isCancelText(label)
            }
            if (genericAxNode != null && ActionExecutor.click(genericAxNode)) {
                Log.i(TAG, "[cancel] Tapped PickMe Cancel via accessibility (any position)")
                return@AutomationStep StepResult.Success
            }

            // ==== OCR fallback — Flutter-based PickMe often has no
            // accessible text at all. Prefer blocks in the top-right region.
            val ocr = ScreenReader.captureAndRead(service)
                ?: return@AutomationStep StepResult.Retry("No screen capture")

            val cancelBlocks = ocr.blocks.filter { block ->
                block.bounds != null && isCancelText(block.text)
            }
            if (cancelBlocks.isEmpty()) {
                Log.w(TAG, "[cancel] No 'Cancel' OCR block found — retrying (OCR head: ${ocr.fullText.take(200)})")
                return@AutomationStep StepResult.Retry("No 'Cancel' block visible")
            }

            val topRight = cancelBlocks.firstOrNull { block ->
                val b = block.bounds!!
                b.centerY() <= topBoundary && b.centerX() >= rightBoundary
            }
            val target = topRight ?: cancelBlocks.first()
            val b = target.bounds!!
            val position = if (topRight != null) "top-right" else "fallback (any)"
            Log.i(TAG, "[cancel] Tapping PickMe Cancel via OCR at $position (${b.centerX()}, ${b.centerY()})")
            ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
            StepResult.Success
        }
    ))

    private fun swipeUpPostAcceptPanel() = ifCancelState("post", AutomationStep(
        name = "Swipe up PickMe driver panel",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 6_000,
        delayAfterMs = 1500,
        maxRetries = 2,
        action = { _, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")
            val (screenW, screenH) = ActionExecutor.getScreenSize(service)
            val centerX = screenW / 2f
            var startY = screenH * 0.78f
            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                val anchors = listOf("driver is on the way", "your driver", "arriving", "contact driver")
                for (a in anchors) {
                    val b = ScreenReader.findTextBlocks(ocr, a).firstOrNull()?.bounds
                    if (b != null) { startY = b.centerY().toFloat(); break }
                }
            }
            val endY = screenH * 0.20f
            ActionExecutor.swipe(service, centerX, startY, centerX, endY, durationMs = 500)
            kotlinx.coroutines.delay(1200)
            StepResult.Success
        }
    ))

    private fun tapCancelTrip() = ifCancelState("post", AutomationStep(
        name = "Tap 'Cancel trip'",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 8_000,
        delayAfterMs = 1500,
        maxRetries = 3,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")
            val node = NodeFinder.findByText(root, "Cancel trip")
                ?: NodeFinder.findByText(root, "CANCEL TRIP")
            if (node != null && ActionExecutor.click(node)) return@AutomationStep StepResult.Success
            val ocr = ScreenReader.captureAndRead(service)
                ?: return@AutomationStep StepResult.Retry("No screen capture")
            val block = ScreenReader.findTextBlocks(ocr, "Cancel trip").firstOrNull()
                ?: ScreenReader.findTextBlocks(ocr, "CANCEL TRIP").firstOrNull()
            if (block?.bounds != null) {
                val b = block.bounds!!
                ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                return@AutomationStep StepResult.Success
            }
            StepResult.Retry("No 'Cancel trip' found")
        }
    ))

    private fun tapCancelBookingConfirm() = ifCancelState("post", AutomationStep(
        name = "Tap 'Cancel booking'",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 8_000,
        delayAfterMs = 1500,
        maxRetries = 3,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")
            val node = NodeFinder.findByText(root, "Cancel booking")
                ?: NodeFinder.findByText(root, "CANCEL BOOKING")
                ?: NodeFinder.findByText(root, "Yes, cancel")
            if (node != null && ActionExecutor.click(node)) return@AutomationStep StepResult.Success
            val ocr = ScreenReader.captureAndRead(service)
                ?: return@AutomationStep StepResult.Retry("No screen capture")
            val block = ScreenReader.findTextBlocks(ocr, "Cancel booking").firstOrNull()
                ?: ScreenReader.findTextBlocks(ocr, "CANCEL BOOKING").firstOrNull()
                ?: ScreenReader.findTextBlocks(ocr, "Yes, cancel").firstOrNull()
            if (block?.bounds != null) {
                val b = block.bounds!!
                ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                return@AutomationStep StepResult.Success
            }
            StepResult.Retry("No 'Cancel booking' found")
        }
    ))

    private fun tapCancelReason() = ifCancelState("post", AutomationStep(
        name = "Select cancel reason",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 8_000,
        delayAfterMs = 1000,
        maxRetries = 3,
        action = { _, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")
            val ocr = ScreenReader.captureAndRead(service)
                ?: return@AutomationStep StepResult.Retry("No screen capture")
            val reasonCandidates = listOf(
                "Not required a ride right now",
                "Not required",
                "Don't need the ride",
                "Changed my mind"
            )
            for (r in reasonCandidates) {
                val block = ScreenReader.findTextBlocks(ocr, r).firstOrNull()
                if (block?.bounds != null) {
                    val b = block.bounds!!
                    Log.i(TAG, "[cancel] Tapping reason '$r' at (${b.centerX()}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                    return@AutomationStep StepResult.Success
                }
            }
            // Reason screens vary between PickMe versions — skip cleanly if none of
            // the known reasons appear so we can still try Submit.
            Log.i(TAG, "[cancel] No known reason option visible, skipping")
            StepResult.Skip("No reason screen")
        }
    ))

    private fun tapCancelSubmit() = ifCancelState("post", AutomationStep(
        name = "Tap cancel Submit",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 8_000,
        delayAfterMs = 1500,
        maxRetries = 3,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")
            val node = NodeFinder.findByText(root, "Submit")
                ?: NodeFinder.findByText(root, "SUBMIT")
                ?: NodeFinder.findByText(root, "Done")
            if (node != null && ActionExecutor.click(node)) return@AutomationStep StepResult.Success
            val ocr = ScreenReader.captureAndRead(service)
                ?: return@AutomationStep StepResult.Retry("No screen capture")
            val block = ScreenReader.findTextBlocks(ocr, "Submit").firstOrNull()
                ?: ScreenReader.findTextBlocks(ocr, "SUBMIT").firstOrNull()
            if (block?.bounds != null) {
                val b = block.bounds!!
                ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                return@AutomationStep StepResult.Success
            }
            // No submit button — reason may have auto-confirmed cancellation
            Log.i(TAG, "[cancel] No Submit button visible, continuing")
            StepResult.Skip("No Submit button")
        }
    ))

    private fun verifyCancelledAndFinalize(context: Context) = AutomationStep(
        name = "Verify PickMe cancelled",
        waitCondition = { true },
        timeoutMs = 10_000,
        delayAfterMs = 1000,
        maxRetries = 1,
        action = { _, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            suspend fun onRideInProgress(): Boolean {
                val ocr = ScreenReader.captureAndRead(service) ?: return true
                val text = ocr.fullText.lowercase()
                return text.contains("driver is on the way") ||
                    text.contains("your driver") ||
                    text.contains("arriving") ||
                    text.contains("contact driver") ||
                    text.contains("cancel trip") ||
                    text.contains("cancel booking")
            }

            if (!onRideInProgress()) {
                Log.i(TAG, "[cancel] PickMe cancelled cleanly")
                return@AutomationStep StepResult.Success
            }
            Log.w(TAG, "[cancel] Still on ride-in-progress — emergency back gestures")
            repeat(3) {
                ActionExecutor.pressBack(service)
                kotlinx.coroutines.delay(500)
            }
            if (!onRideInProgress()) {
                Log.w(TAG, "[cancel] Cancelled via back gestures")
                return@AutomationStep StepResult.Success
            }
            Log.e(TAG, "[cancel] Back gestures failed — force-closing PickMe")
            AutomationEngine.forceCloseApp(context, PACKAGE)
            kotlinx.coroutines.delay(2000)
            StepResult.Failure("RACE_CANCEL_FAILED_PICKME")
        }
    )

    /**
     * Tap the "Confirm pickup" button that appears after tapping "Book Now".
     */
    private fun tapConfirmPickup() = AutomationStep(
        name = "Tap Confirm Pickup",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 15_000,
        delayAfterMs = 800,
        maxRetries = 2,
        action = { _, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // Quick accessibility attempt (instant if the button is a node).
            val confirmNode = NodeFinder.findByText(service.getRootNode(), "Confirm pickup")
                ?: NodeFinder.findByText(service.getRootNode(), "Confirm Pickup")
            if (confirmNode != null && ActionExecutor.click(confirmNode)) {
                Log.i(TAG, "Tapped 'Confirm pickup' via accessibility")
                return@AutomationStep StepResult.Success
            }

            // OCR path, readiness-gated. Match the CONFIRM PICKUP button but
            // exclude the "Confirm your pickup" title, and prefer the lowest
            // match (the button sits at the bottom). Tap only once it is stable.
            val tapped = ActionExecutor.tapTextWhenReady(
                service = service,
                timeoutMs = 12000,
                preferLowest = true
            ) { block ->
                block.text.contains("Confirm", ignoreCase = true) &&
                    !block.text.contains("your", ignoreCase = true)
            }

            if (tapped) StepResult.Success
            else StepResult.Retry("Could not find 'Confirm pickup' button")
        }
    )
}
