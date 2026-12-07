package com.jayathu.automata.scripts

import android.content.Context
import android.graphics.Rect
import android.util.Log
import com.jayathu.automata.engine.ActionExecutor
import com.jayathu.automata.engine.SecureLog
import com.jayathu.automata.engine.AutomationEngine
import com.jayathu.automata.engine.AutomationStep
import com.jayathu.automata.engine.NodeFinder
import com.jayathu.automata.engine.OcrResult
import com.jayathu.automata.engine.ScreenReader
import com.jayathu.automata.engine.StepContext
import com.jayathu.automata.engine.StepResult
import com.jayathu.automata.engine.UiInspector
import com.jayathu.automata.service.AutomataAccessibilityService

/**
 * Uber automation script — hybrid accessibility + OCR approach.
 *
 * Uber flow:
 *   1. Launch Uber → may show "ride again" prompt → tap Skip
 *   2. Home screen → tap "Where to?" search bar
 *   3. Search screen → starting location already filled, enter destination in "Where to" field
 *      (or tap from history below)
 *   4. Select search result → ride options screen
 *   5. Ride types: Tuk, Moto, Zip
 *   6. Read price (do NOT book)
 */
object UberScript {

    private const val TAG = "UberScript"
    private const val PACKAGE = "com.ubercab"

    // Text labels
    private const val WHERE_TO_TEXT = "Where to?"

    // Plus Codes contain a '+' and match this pattern (e.g. "6JRXVVW4+8GQ")
    private val PLUS_CODE_REGEX = Regex("^[2-9A-Z]{4,8}\\+[2-9A-Z]{2,4}$", RegexOption.IGNORE_CASE)
    private fun isPlusCode(text: String) = PLUS_CODE_REGEX.matches(text.trim())

    // Uber ride type names (standard + intercity variants)
    private const val TUK_TEXT = "Tuk"
    private const val MOTO_TEXT = "Moto"
    private const val ZIP_TEXT = "Zip"

    // All known Uber ride type labels for detection
    private val ALL_RIDE_TYPES = listOf(
        "Moto", "Tuk", "Zip",
        "Tuk Intercity", "Zip Intercity", "Van Intercity",
        "UberX", "UberXL", "Comfort"
    )

    /**
     * Shared helper to tap the "Continue" button via OCR or accessibility.
     * Used by intercity prompt handlers.
     */
    private suspend fun tapContinueButton(
        service: AutomataAccessibilityService,
        root: android.view.accessibility.AccessibilityNodeInfo
    ): StepResult {
        val candidates = listOf("Continue", "CONTINUE", "Continue anyway", "Yes, continue", "OK")
        // Accessibility first — most reliable when the button is real.
        for (label in candidates) {
            val node = NodeFinder.findByText(root, label, exact = true)
                ?: NodeFinder.findByText(root, label)
            if (node != null) {
                Log.i(TAG, "Tapping '$label' via accessibility")
                if (ActionExecutor.click(node)) return StepResult.Success
            }
        }
        // OCR fallback.
        val ocr = ScreenReader.captureAndRead(service)
        if (ocr != null) {
            for (label in candidates) {
                val blocks = ScreenReader.findTextBlocks(ocr, label)
                if (blocks.isNotEmpty() && blocks.first().bounds != null) {
                    val b = blocks.first().bounds!!
                    Log.i(TAG, "Tapping '$label' via OCR at (${b.centerX()}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                    return StepResult.Success
                }
            }
        }
        return StepResult.Retry("Could not find 'Continue' button")
    }

    fun buildSteps(context: Context, destination: String, rideType: String, pickupAddress: String = ""): List<AutomationStep> {
        val steps = mutableListOf(
            verifyAppInstalled(context),
            launchApp(context),
            SystemDialogs.grantLocationPermissionStep(PACKAGE),
            checkAppSetupComplete(),
            checkAppLanguage(),
            handleSkipPrompt(),
            tapWhereToField()
        )

        if (pickupAddress.isNotBlank()) {
            // Custom pickup — sequential flow matching Uber's UI:
            // 1. Type pickup → select from dropdown (Uber stays on search screen)
            // 2. Type destination → select from dropdown (Uber navigates to ride options)
            steps.add(enterPickupAddress(pickupAddress))
            steps.add(selectPickupSearchResult(pickupAddress))
            steps.add(enterDestination(destination))
            steps.add(selectSearchResult(destination))
        } else {
            // No custom pickup: enter destination first directly in the "Where to?" field.
            // This avoids the cached destination issue entirely since we go straight to dest.
            steps.add(enterDestination(destination))
            steps.add(selectSearchResult(destination))
        }

        val mapped = mapRideType(rideType)
        steps.addAll(listOf(
            waitForRideOptions(),
            readPrice(mapped)
        ))
        // If readPrice couldn't find a fare next to the ride type, enter the booking flow
        // to reveal the price on the "Confirming ride" screen and cancel. Steps are gated
        // by collectedData["uber_price_fallback_needed"] and skip cleanly in the normal case.
        steps.addAll(buildFallbackPriceReadSteps(mapped, context))

        return steps
    }

    /**
     * Race-mode booking from a cold launch. Mirrors the proven navigation in
     * [buildSteps] (which powers Cheapest/Fastest) but skips the price-read
     * stage, then appends the booking tail. Earlier versions of this method
     * relied on a monolithic `ensureOnRideOptionsScreen` that didn't handle
     * the setup/skip-prompt/home-screen transitions, which caused
     * "Ride options did not appear" timeouts on cold launch.
     */
    fun buildBookingSteps(context: Context, destination: String, rideType: String, pickupAddress: String = "", autoBypassSomeoneElse: Boolean = true): List<AutomationStep> {
        val mapped = mapRideType(rideType)
        val steps = mutableListOf(
            verifyAppInstalled(context),
            launchApp(context),
            SystemDialogs.grantLocationPermissionStep(PACKAGE),
            checkAppSetupComplete(),
            checkAppLanguage(),
            handleSkipPrompt(),
            tapWhereToField()
        )

        if (pickupAddress.isNotBlank()) {
            steps.add(enterPickupAddress(pickupAddress))
            steps.add(selectPickupSearchResult(pickupAddress))
            steps.add(enterDestination(destination))
            steps.add(selectSearchResult(destination))
        } else {
            steps.add(enterDestination(destination))
            steps.add(selectSearchResult(destination))
        }

        // Wait for ride options to render — no price read, race mode doesn't need prices.
        steps.add(waitForRideOptions())

        // Booking tail.
        steps.add(selectRideType(mapped))
        steps.add(tapChooseRide(mapped))
        if (mapped == ZIP_TEXT) {
            // Intercity keeps its existing sequential tail — the fare-expired
            // recovery loop would also need to re-run the intercity subprompts,
            // which is deferred to a follow-up.
            steps.add(handleIntercityTripPrompt())
            steps.add(handleDepartureTimePrompt())
            steps.add(tapBookIntercityTrip())
            steps.add(handleForMePrompt())
            steps.add(tapConfirmPickup())
            steps.add(handleConfirmNewFarePrompt())
            steps.add(handleContinueWithoutFarePrompt())
            if (autoBypassSomeoneElse) {
                steps.add(handleNotForSomeoneElsePrompt())
            }
        } else {
            // Non-intercity: submit inside a fare-expired recovery loop. On
            // popup, dismiss + re-select vehicle + retry (up to 3 attempts).
            steps.add(handleForMePrompt())
            steps.add(submitBookingWithFareRecovery(mapped, autoBypassSomeoneElse))
        }
        return steps
    }

    /**
     * Quick booking steps — brings Uber back to foreground (still on ride options screen)
     * and taps Choose ride. Used when the app was already navigated during price reading.
     */
    fun buildQuickBookingSteps(context: Context, rideType: String, destination: String = "", autoBypassSomeoneElse: Boolean = true): List<AutomationStep> {
        // resumeApp preserves app state (ride options screen with correct destination),
        // so no need to verify destination — just select ride type and book.
        val mapped = mapRideType(rideType)
        val steps = mutableListOf(
            resumeApp(context),
            selectRideType(mapped),
            tapChooseRide(mapped)
        )
        // Uber only shows the intercity flow (trip type, departure time, book) for Zip
        if (mapped == ZIP_TEXT) {
            steps.add(handleIntercityTripPrompt())
            steps.add(handleDepartureTimePrompt())
            steps.add(tapBookIntercityTrip())
        }
        steps.add(handleForMePrompt())
        steps.add(tapConfirmPickup())
        steps.add(handleConfirmNewFarePrompt())
        steps.add(handleContinueWithoutFarePrompt())
        if (autoBypassSomeoneElse) {
            steps.add(handleNotForSomeoneElsePrompt())
        }
        return steps
    }

    /**
     * Fix OCR-dropped decimal points in prices.
     * Sri Lankan ride prices are typically 100–9999 LKR with 2 decimal places.
     * If OCR drops the dot (e.g. "50861" instead of "508.61"), detect and fix it.
     */
    private fun normalizePrice(price: String): String {
        // Already has a decimal point — trust it
        if (price.contains(".")) return price

        val value = price.toDoubleOrNull() ?: return price

        // If the price looks unreasonably high (>= 10000) and has 5+ digits,
        // it's likely missing a decimal point. Insert one 2 digits from the end.
        if (value >= 10000 && price.length >= 5) {
            val corrected = price.substring(0, price.length - 2) + "." + price.substring(price.length - 2)
            SecureLog.i(TAG, "Price normalization: '$price' → '$corrected' (likely dropped decimal)")
            return corrected
        }

        return price
    }

    private fun mapRideType(rideType: String): String {
        return when (rideType.lowercase()) {
            "bike", "moto" -> MOTO_TEXT
            "tuk" -> TUK_TEXT
            "car", "zip" -> ZIP_TEXT
            else -> rideType
        }
    }

    private fun verifyAppInstalled(context: Context) = AutomationStep(
        name = "Verify Uber installed",
        waitCondition = { true },
        timeoutMs = 5_000,
        action = { _, _ ->
            if (AutomationEngine.isAppInstalled(context, PACKAGE)) {
                StepResult.Success
            } else {
                StepResult.Failure("Uber app is not installed")
            }
        }
    )

    private fun resumeApp(context: Context) = AutomationStep(
        name = "Resume Uber",
        waitCondition = { true },
        timeoutMs = 5_000,
        delayAfterMs = 300,
        action = { _, _ ->
            if (AutomationEngine.bringToForeground(context, PACKAGE)) {
                Log.i(TAG, "Bringing Uber back to foreground")
                awaitForeground()
                StepResult.Success
            } else {
                StepResult.Failure("Could not resume Uber")
            }
        }
    )

    /**
     * After resuming Uber, verify the ride options screen still shows the correct destination.
     * Uber sometimes replaces the destination with a cached location (e.g. "Home") when
     * the app is brought back from the background.
     * If the destination is wrong, navigate back to search and re-enter it.
     */
    private fun verifyDestinationAfterResume(destination: String) = AutomationStep(
        name = "Verify destination after resume",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 30_000,
        delayAfterMs = 1500,
        maxRetries = 5,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            val ocr = ScreenReader.captureAndRead(service)
            if (ocr == null) {
                return@AutomationStep StepResult.Retry("Could not read screen")
            }

            // Check we're on ride options
            val hasPrice = ocr.fullText.contains("LKR", true) || ocr.fullText.contains("Rs", true)
            val hasVehicle = ocr.fullText.contains("Moto", true) ||
                    ocr.fullText.contains("Tuk", true) || ocr.fullText.contains("Zip", true)

            if (!hasPrice || !hasVehicle) {
                Log.w(TAG, "Not on ride options screen after resume — retrying")
                return@AutomationStep StepResult.Retry("Not on ride options screen")
            }

            // Check if the correct destination is shown on screen (route info at the top)
            val destWords = destination.split(" ").filter { it.length > 2 }
            val topBlocks = ocr.blocks.filter { block ->
                val top = block.bounds?.top ?: 0
                top in 0..400
            }
            val topText = topBlocks.joinToString(" ") { it.text }
            val hasCorrectDest = destWords.any { word ->
                topText.contains(word, ignoreCase = true)
            }

            if (hasCorrectDest) {
                SecureLog.verbose(TAG, "Destination verified after resume: found destination words in '$topText'")
                return@AutomationStep StepResult.Success
            }

            // Wrong destination — Uber swapped it (e.g. to "Home")
            SecureLog.w(TAG, "Wrong destination after resume! Route shows: '$topText', expected words from: '$destination'")
            Log.i(TAG, "Navigating back to fix destination...")

            // Tap the route/destination area at the top to go back to search
            val routeBlock = topBlocks.filter { it.text.length > 3 }.lastOrNull { it.bounds != null }
            if (routeBlock?.bounds != null) {
                val b = routeBlock.bounds!!
                Log.i(TAG, "Tapping route area: '${routeBlock.text}' at (${b.centerX()}, ${b.centerY()})")
                ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
            } else {
                Log.i(TAG, "Tapping top area to edit route")
                ActionExecutor.tapAtCoordinates(service, ActionExecutor.screenCenterX(service), ActionExecutor.getScreenSize(service).second * 0.085f)
            }
            kotlinx.coroutines.delay(2000)

            // Now on search screen — find and fill destination field
            val freshRoot = service.getRootNode() ?: root
            val editFields = NodeFinder.findAllNodesRecursive(freshRoot) { it.isEditable }
            Log.i(TAG, "Found ${editFields.size} editable field(s) after navigating back")

            val destField = if (editFields.size >= 2) {
                editFields.find { f ->
                    val t = f.text?.toString() ?: ""
                    t.isEmpty() || t.contains("Where to", true) || t.contains("Search", true) ||
                    t.contains("destination", true)
                } ?: editFields.last()
            } else {
                editFields.firstOrNull()
            }

            if (destField != null) {
                ActionExecutor.tapNodeCenter(service, destField)
                kotlinx.coroutines.delay(500)

                val freshRoot2 = service.getRootNode() ?: freshRoot
                val freshFields = NodeFinder.findAllNodesRecursive(freshRoot2) { it.isEditable }
                val activeField = freshFields.find { f ->
                    val t = f.text?.toString() ?: ""
                    t.isEmpty() || t.contains("Where to", true) || t.contains("Search", true) ||
                    t.contains("destination", true)
                } ?: freshFields.lastOrNull() ?: destField

                ActionExecutor.click(activeField)
                kotlinx.coroutines.delay(300)
                activeField.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS)
                ActionExecutor.clearText(activeField)
                ActionExecutor.setTextWithRetrigger(activeField, destination)
                SecureLog.verbose(TAG, "Re-entered destination: $destination")
                kotlinx.coroutines.delay(1500)

                // Select search result
                val searchOcr = ScreenReader.captureAndRead(service)
                if (searchOcr != null) {
                    val skipTexts = setOf("Pick-up now", "For me", "Search in a different", "Plan your trip", "Where to")
                    val screenHeight = ActionExecutor.getScreenSize(service).second
                    val maxY = (screenHeight * 0.65).toInt()
                    // Get bottom of editable fields to avoid tapping the text field itself
                    val freshRoot2 = service.getRootNode() ?: root
                    val editFields = NodeFinder.findAllNodesRecursive(freshRoot2) { it.isEditable }
                    val fieldsBottom = editFields.maxOfOrNull { f ->
                        val r = android.graphics.Rect(); f.getBoundsInScreen(r); r.bottom
                    } ?: (screenHeight * 0.30).toInt()
                    val minY = fieldsBottom + 20
                    val candidates = searchOcr.blocks.filter { block ->
                        val top = block.bounds?.top ?: 0
                        top in minY..maxY && block.text.length > 3 &&
                        skipTexts.none { block.text.contains(it, true) }
                    }.sortedBy { it.bounds?.top ?: Int.MAX_VALUE }

                    val leftTapX = ActionExecutor.getScreenSize(service).first * 0.25f

                    // Word match first
                    val wordMatch = destWords.firstNotNullOfOrNull { word ->
                        candidates.find { it.text.contains(word, true) }
                    }
                    val distMatch = candidates.find { it.text.contains(Regex("\\d+\\.?\\d*\\s*mi\\b")) }
                    val match = wordMatch ?: distMatch ?: candidates.firstOrNull()

                    if (match?.bounds != null) {
                        val b = match.bounds!!
                        Log.i(TAG, "Selecting corrected destination result: '${match.text}'")
                        ActionExecutor.tapAtCoordinates(service, leftTapX, b.centerY().toFloat())
                        kotlinx.coroutines.delay(3000)

                        // Verify we're back on ride options
                        val afterOcr = ScreenReader.captureAndRead(service)
                        if (afterOcr != null) {
                            val backOnRideOptions = (afterOcr.fullText.contains("LKR", true) || afterOcr.fullText.contains("Rs", true)) &&
                                    (afterOcr.fullText.contains("Moto", true) || afterOcr.fullText.contains("Tuk", true) || afterOcr.fullText.contains("Zip", true))
                            if (backOnRideOptions) {
                                Log.i(TAG, "Destination corrected, back on ride options")
                                return@AutomationStep StepResult.Success
                            }
                        }
                    }
                }
            }

            StepResult.Retry("Could not correct destination after resume")
        }
    )

    private fun launchApp(context: Context) = AutomationStep(
        name = "Launch Uber",
        waitCondition = { true },
        timeoutMs = 5_000,
        delayAfterMs = 300,
        action = { _, _ ->
            if (AutomationEngine.launchApp(context, PACKAGE)) {
                // Rapidly wait for Uber to be foreground instead of a fixed 2s.
                awaitForeground()
                StepResult.Success
            } else {
                StepResult.Failure("Failed to launch Uber")
            }
        }
    )

    /**
     * Polls briefly for Uber to become the foreground app, so launch/resume
     * proceed the instant it is up instead of after a fixed delay. Downstream
     * steps still wait for the specific interactive screen they need.
     */
    private suspend fun awaitForeground(timeoutMs: Long = 6000) {
        val service = AutomataAccessibilityService.instance.value ?: return
        ActionExecutor.waitForNode(
            rootProvider = { service.getRootNode() },
            timeoutMs = timeoutMs
        ) { it.packageName?.toString() == PACKAGE }
    }

    /**
     * Fail fast with a clear message if Uber is set to Sinhala or Tamil. The
     * engine reads screens with ML Kit's Latin OCR, which cannot decode those
     * scripts, so downstream text hooks would miss. Uber exposes a rich
     * accessibility tree, so this catches the non-English case reliably.
     */
    private fun checkAppLanguage() = AutomationStep(
        name = "Check Uber language",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 5_000,
        action = { root, _ ->
            if (SystemDialogs.isNonEnglishUi(root)) {
                Log.w(TAG, "Uber appears to be in Sinhala/Tamil")
                StepResult.Failure("NON_ENGLISH_UI:Uber")
            } else {
                StepResult.Skip("Language check passed")
            }
        }
    )

    /**
     * Detects if Uber is showing a first-time setup screen (phone number entry,
     * registration, permissions) and fails with a clear message.
     */
    private fun checkAppSetupComplete() = AutomationStep(
        name = "Check Uber setup",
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

            val isSetupScreen = text.contains("enter your mobile number") ||
                    text.contains("enter your phone number") ||
                    text.contains("what's your number") ||
                    text.contains("sign up") ||
                    text.contains("create your account") ||
                    text.contains("create account") ||
                    text.contains("verify your") ||
                    text.contains("verification code") ||
                    text.contains("enter the 4-digit") ||
                    text.contains("enter otp") ||
                    text.contains("get started with uber") ||
                    text.contains("welcome to uber")

            if (isSetupScreen) {
                Log.w(TAG, "Uber setup/registration screen detected")
                return@AutomationStep StepResult.Failure(
                    "Uber is not set up. Please open Uber, complete the registration, and try again."
                )
            }

            StepResult.Skip("App setup OK")
        }
    )

    /**
     * Handle the "ride again with previous driver" prompt if it appears.
     * Tap "Skip" or similar dismiss button. If no prompt, just proceed.
     */
    private fun handleSkipPrompt() = AutomationStep(
        name = "Handle skip prompt (if any)",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 5_000,
        delayAfterMs = 500,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // Check if there's a "Skip" or dismiss button via accessibility
            val skipNode = NodeFinder.findByText(root, "Skip")
                ?: NodeFinder.findByText(root, "Not now")
                ?: NodeFinder.findByText(root, "Dismiss")
                ?: NodeFinder.findByContentDescription(root, "Close")

            if (skipNode != null) {
                Log.i(TAG, "Found skip/dismiss button: ${skipNode.text ?: skipNode.contentDescription}")
                ActionExecutor.click(skipNode)
                return@AutomationStep StepResult.Success
            }

            // OCR fallback
            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                SecureLog.verbose(TAG, "Initial screen OCR: ${ocr.fullText.take(300)}")
                val skipBlocks = ScreenReader.findTextBlocks(ocr, "Skip")
                if (skipBlocks.isNotEmpty() && skipBlocks.first().bounds != null) {
                    val b = skipBlocks.first().bounds!!
                    Log.i(TAG, "Tapping 'Skip' via OCR at (${b.centerX()}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                    return@AutomationStep StepResult.Success
                }

                // No skip prompt — check if we're already on the home screen
                if (ocr.fullText.contains("Where to", ignoreCase = true) ||
                    ocr.fullText.contains("Where to?", ignoreCase = true)) {
                    Log.i(TAG, "No skip prompt, already on home screen")
                    return@AutomationStep StepResult.Skip("No prompt to skip")
                }
            }

            // No prompt found, proceed anyway
            Log.i(TAG, "No skip prompt detected, proceeding")
            StepResult.Skip("No skip prompt")
        }
    )

    private fun tapWhereToField() = AutomationStep(
        name = "Tap 'Where to?' field",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 10_000,
        delayAfterMs = 800,
        maxRetries = 3,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // Try accessibility first
            val node = NodeFinder.findByText(root, WHERE_TO_TEXT)
                ?: NodeFinder.findByText(root, "Search destination")
                ?: NodeFinder.findByContentDescription(root, WHERE_TO_TEXT)

            if (node != null) {
                Log.i(TAG, "Found 'Where to?' via accessibility, clicking")
                if (ActionExecutor.click(node)) {
                    return@AutomationStep StepResult.Success
                }
            }

            // OCR fallback
            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                SecureLog.verbose(TAG, "Home screen OCR: ${ocr.fullText.take(300)}")
                val blocks = ScreenReader.findTextBlocks(ocr, "Where to")
                if (blocks.isNotEmpty() && blocks.first().bounds != null) {
                    val b = blocks.first().bounds!!
                    Log.i(TAG, "Tapping 'Where to?' via OCR at (${b.centerX()}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                    return@AutomationStep StepResult.Success
                }
            }

            StepResult.Retry("Could not find 'Where to?' field")
        }
    )

    /**
     * Enter pickup address in the pickup field (first editable field on search screen).
     * The pickup field usually shows the current location name.
     */
    private fun enterPickupAddress(pickupAddress: String) = AutomationStep(
        name = "Enter pickup address",
        waitCondition = { root ->
            NodeFinder.hasNode(root) { it.isEditable }
        },
        timeoutMs = 10_000,
        delayAfterMs = 500,
        maxRetries = 3,
        action = { root, _ ->
            // Find ALL editable fields — pickup is the first one (has current location text)
            val allEditFields = NodeFinder.findAllNodesRecursive(root) { it.isEditable }
            Log.i(TAG, "Found ${allEditFields.size} editable field(s) for pickup")
            for ((i, field) in allEditFields.withIndex()) {
                Log.i(TAG, "  Field $i: text='${field.text}' hint='${field.hintText}'")
            }

            // Pickup is the first editable field (has current location or placeholder)
            val pickupField = allEditFields.firstOrNull()
            if (pickupField != null) {
                Log.i(TAG, "Setting pickup on first field, current text='${pickupField.text}'")
                // Tap the field like a real user to activate the text listener
                ActionExecutor.click(pickupField)
                kotlinx.coroutines.delay(300)
                pickupField.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS)
                ActionExecutor.clearText(pickupField)
                if (ActionExecutor.setTextWithRetrigger(pickupField, pickupAddress)) {
                    SecureLog.verbose(TAG, "Pickup address set: $pickupAddress")
                    // Poll for search suggestions instead of fixed delay
                    val svc = AutomataAccessibilityService.instance.value
                    if (svc != null) {
                        val pollStart = System.currentTimeMillis()
                        val screenHeight = ActionExecutor.getScreenSize(svc).second
                        val editFields = NodeFinder.findAllNodesRecursive(svc.getRootNode() ?: root) { it.isEditable }
                        val fieldsBottom = editFields.maxOfOrNull { f ->
                            val r = android.graphics.Rect(); f.getBoundsInScreen(r); r.bottom
                        } ?: (screenHeight * 0.30).toInt()
                        val minY = fieldsBottom + 20
                        val maxY = (screenHeight * 0.65).toInt()
                        while (System.currentTimeMillis() - pollStart < 2000) {
                            val pollOcr = ScreenReader.captureAndRead(svc)
                            if (pollOcr != null) {
                                val hasSuggestions = pollOcr.blocks.any { block ->
                                    val top = block.bounds?.top ?: 0
                                    top in minY..maxY && block.text.length > 3
                                }
                                if (hasSuggestions) {
                                    Log.i(TAG, "Pickup suggestions appeared after ${System.currentTimeMillis() - pollStart}ms")
                                    break
                                }
                            }
                            kotlinx.coroutines.delay(300)
                        }
                    }
                    return@AutomationStep StepResult.Success
                }
            }

            StepResult.Retry("No editable field found for pickup")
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
        timeoutMs = 15_000,
        delayAfterMs = 1000,
        maxRetries = 5,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // If already on ride options, Uber resolved pickup automatically — skip
            val preCheckOcr = ScreenReader.captureAndRead(service)
            if (preCheckOcr != null) {
                val hasPrice = preCheckOcr.fullText.contains("LKR", true) || preCheckOcr.fullText.contains("Rs", true)
                val hasVehicle = preCheckOcr.fullText.contains("Moto", true) ||
                        preCheckOcr.fullText.contains("Tuk", true) || preCheckOcr.fullText.contains("Zip", true)
                if (hasPrice && hasVehicle) {
                    Log.i(TAG, "Already on ride options — pickup was auto-resolved, skipping")
                    return@AutomationStep StepResult.Skip("Pickup auto-resolved")
                }
            }

            // Brief pause for the most relevant result to settle at the top
            kotlinx.coroutines.delay(50)

            val isPlusCodePickup = isPlusCode(pickupAddress)
            val pickupWords = pickupAddress.split(" ").filter { it.length > 2 }
            val screenHeight = ActionExecutor.getScreenSize(service).second
            val resultsMaxY = (screenHeight * 0.65).toInt()

            // Find the bottom of the editable fields so we only tap search results BELOW them.
            val editableFields = NodeFinder.findAllNodesRecursive(root) { it.isEditable }
            val fieldsBottomY = editableFields.maxOfOrNull { field ->
                val rect = android.graphics.Rect()
                field.getBoundsInScreen(rect)
                rect.bottom
            } ?: (screenHeight * 0.30).toInt()
            val resultsMinY = fieldsBottomY + 20
            Log.i(TAG, "Pickup results Y range: $resultsMinY..$resultsMaxY (fields bottom: $fieldsBottomY)")

            val skipTexts = setOf("Pick-up now", "For me", "Search in a different",
                "Plan your trip", "Get more results", "Where to", "Saved places",
                "Set location on map")

            // Wait for search results to stabilize (Uber loads them progressively)
            var stableOcr: com.jayathu.automata.engine.OcrResult? = null
            var previousFirstResult: String? = null
            for (attempt in 1..3) {
                val snapshot = ScreenReader.captureAndRead(service)
                if (snapshot != null) {
                    val candidates = snapshot.blocks.filter { block ->
                        val top = block.bounds?.top ?: 0
                        top in resultsMinY..resultsMaxY && block.text.length > 3 &&
                        skipTexts.none { block.text.contains(it, ignoreCase = true) }
                    }.sortedBy { it.bounds?.top ?: Int.MAX_VALUE }

                    val firstText = candidates.firstOrNull()?.text
                    Log.i(TAG, "Pickup stabilization attempt $attempt: first='$firstText', candidates=${candidates.size}")

                    if (firstText != null && firstText == previousFirstResult) {
                        stableOcr = snapshot
                        break
                    }
                    // If we found a word match, use immediately
                    val hasWordMatch = candidates.any { c ->
                        pickupWords.any { word -> c.text.contains(word, ignoreCase = true) }
                    }
                    if (hasWordMatch && attempt >= 2) {
                        stableOcr = snapshot
                        break
                    }
                    previousFirstResult = firstText
                    stableOcr = snapshot
                }
                if (attempt < 3) kotlinx.coroutines.delay(1000)
            }

            // Try accessibility — skip for Plus Codes (can't distinguish results from UI buttons)
            if (!isPlusCodePickup) {
                val clickableResults = NodeFinder.findAllNodesRecursive(root) {
                    it.isClickable && !it.isEditable && it.text != null && it.text.toString().length > 3
                }

                val uiTexts = setOf("Where to?", "Pick-up now", "For me",
                    "Plan your trip", "Saved places", "Search in a different",
                    "Get more results", "Set location on map")
                val matchingResult = clickableResults.find { node ->
                    val text = node.text.toString()
                    pickupWords.any { word -> text.contains(word, ignoreCase = true) } &&
                    uiTexts.none { text.contains(it, ignoreCase = true) }
                }

                if (matchingResult != null) {
                    Log.i(TAG, "Clicking pickup result via accessibility: ${matchingResult.text}")
                    if (ActionExecutor.click(matchingResult)) {
                        return@AutomationStep StepResult.Success
                    }
                }
            }

            // OCR approach
            val ocr = stableOcr
            if (ocr != null) {
                SecureLog.verbose(TAG, "Pickup search results OCR: ${ocr.fullText.take(500)}")

                // Log all blocks for debugging
                for (block in ocr.blocks) {
                    if (block.bounds != null) {
                        Log.i(TAG, "OCR block: '${block.text.take(60)}' at Y=${block.bounds!!.top}-${block.bounds!!.bottom}")
                    }
                }

                val resultCandidates = ocr.blocks.filter { block ->
                    val top = block.bounds?.top ?: 0
                    top in resultsMinY..resultsMaxY && block.text.length > 3 &&
                    skipTexts.none { block.text.contains(it, ignoreCase = true) }
                }.sortedBy { it.bounds?.top ?: Int.MAX_VALUE }

                Log.i(TAG, "Pickup result candidates (Y=$resultsMinY..$resultsMaxY): ${resultCandidates.size}")

                // Tap on the LEFT side to avoid "Saved places" button on the right
                val leftTapX = ActionExecutor.getScreenSize(service).first * 0.25f

                // Strategy 1: Match by pickup address words
                for (word in pickupWords) {
                    val match = resultCandidates.find { it.text.contains(word, ignoreCase = true) }
                    if (match?.bounds != null) {
                        val b = match.bounds!!
                        Log.i(TAG, "Tapping pickup result matching '$word': '${match.text}' at (left, ${b.centerY()})")
                        ActionExecutor.tapAtCoordinates(service, leftTapX, b.centerY().toFloat())
                        return@AutomationStep StepResult.Success
                    }
                }

                // Strategy 2: Match by distance pattern
                val distanceBlock = resultCandidates.find { block ->
                    block.text.contains(Regex("\\d+\\.?\\d*\\s*mi\\b"))
                }
                if (distanceBlock?.bounds != null) {
                    val b = distanceBlock.bounds!!
                    Log.i(TAG, "Tapping pickup distance line: '${distanceBlock.text}' at (left, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, leftTapX, b.centerY().toFloat())
                    return@AutomationStep StepResult.Success
                }

                // Strategy 3: Tap the first result in the list (topmost candidate)
                val firstResult = resultCandidates.firstOrNull()
                if (firstResult?.bounds != null) {
                    val b = firstResult.bounds!!
                    SecureLog.verbose(TAG, "Tapping first pickup result: '${firstResult.text}' at (left, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, leftTapX, b.centerY().toFloat())
                    return@AutomationStep StepResult.Success
                }
            }

            StepResult.Retry("No pickup search results found")
        }
    )

    private fun enterDestination(destination: String) = AutomationStep(
        name = "Enter destination: $destination",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 20_000,
        delayAfterMs = 500,
        maxRetries = 7,
        action = { root, stepContext ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            val checkOcr = ScreenReader.captureAndRead(service)
            if (checkOcr != null) {
                val hasPrice = checkOcr.fullText.contains("LKR", true) || checkOcr.fullText.contains("Rs", true)
                val hasVehicle = checkOcr.fullText.contains("Moto", true) ||
                        checkOcr.fullText.contains("Tuk", true) || checkOcr.fullText.contains("Zip", true)
                if (hasPrice && hasVehicle) {
                    // We're on ride options screen. This can happen when:
                    // 1. Uber auto-navigated after pickup selection with a cached destination (BAD)
                    // 2. Destination was already entered and Uber navigated here (GOOD)
                    //
                    // If we already typed AND selected the destination in a prior retry, trust it.
                    val alreadySelected = stepContext.collectedData["uber_dest_selected"] == "true"
                    if (alreadySelected) {
                        Log.i(TAG, "Already on ride options after selecting destination — skipping")
                        stepContext.collectedData["destination_verified"] = "true"
                        return@AutomationStep StepResult.Skip("Destination was selected, now on ride options")
                    }

                    // Check if destination words are on screen
                    val destWords = destination.split(" ").filter { it.length > 2 }
                    val hasCorrectDest = destWords.any { word ->
                        checkOcr.fullText.contains(word, ignoreCase = true)
                    }
                    if (hasCorrectDest) {
                        Log.i(TAG, "Already on ride options with correct destination — skipping")
                        stepContext.collectedData["destination_verified"] = "true"
                        return@AutomationStep StepResult.Skip("Already on ride options with correct destination")
                    }

                    // Wrong destination on ride options — tap the route/destination area
                    // at the top to edit it. This preserves the pickup and only changes
                    // the destination. Do NOT press Back — that resets both fields.
                    SecureLog.verbose(TAG, "On ride options with wrong destination — tapping route area to edit for '$destination'")

                    val routeBlocks = checkOcr.blocks.filter { block ->
                        val top = block.bounds?.top ?: 0
                        top in 50..350 && block.text.length > 3
                    }
                    // Tap the LAST route block (usually the destination line, below pickup)
                    val routeBlock = routeBlocks.lastOrNull { it.bounds != null }
                    if (routeBlock?.bounds != null) {
                        val b = routeBlock.bounds!!
                        SecureLog.verbose(TAG, "Tapping destination in route area: '${routeBlock.text}' at (${b.centerX()}, ${b.centerY()})")
                        ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                    } else {
                        // Fallback: tap the route area where destination typically appears
                        val screenHeight = ActionExecutor.getScreenSize(service).second
                        Log.i(TAG, "Tapping route area fallback for destination edit")
                        ActionExecutor.tapAtCoordinates(service, ActionExecutor.screenCenterX(service), screenHeight * 0.12f)
                    }
                    kotlinx.coroutines.delay(2000)
                    return@AutomationStep StepResult.Retry("Navigating to edit destination")
                }
            }

            // Not on ride options — we're on the search screen. Find editable fields.
            var allEditFields = NodeFinder.findAllNodesRecursive(root) { it.isEditable }
            Log.i(TAG, "Found ${allEditFields.size} editable field(s)")

            // If no editable fields, try re-tapping "Where to?" to open search screen
            if (allEditFields.isEmpty()) {
                Log.i(TAG, "No editable fields — re-tapping 'Where to?' to open search screen")
                val whereNode = NodeFinder.findByText(root, WHERE_TO_TEXT)
                if (whereNode != null) {
                    ActionExecutor.click(whereNode)
                } else if (checkOcr != null) {
                    val blocks = ScreenReader.findTextBlocks(checkOcr, "Where to")
                    if (blocks.isNotEmpty() && blocks.first().bounds != null) {
                        val b = blocks.first().bounds!!
                        ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                    }
                }
                kotlinx.coroutines.delay(2000)
                val freshRoot = service.getRootNode() ?: root
                allEditFields = NodeFinder.findAllNodesRecursive(freshRoot) { it.isEditable }
                Log.i(TAG, "After re-tap: found ${allEditFields.size} editable field(s)")
            }

            for ((i, field) in allEditFields.withIndex()) {
                Log.i(TAG, "  Field $i: text='${field.text}' hint='${field.hintText}'")
            }

            // Find the destination field: prefer empty/placeholder, or the last one
            val destField = if (allEditFields.size >= 2) {
                val emptyField = allEditFields.find { field ->
                    val text = field.text?.toString() ?: ""
                    text.isEmpty() || text.contains("Where to", ignoreCase = true) ||
                    text.contains("Search", ignoreCase = true) ||
                    text.contains("destination", ignoreCase = true)
                }
                if (emptyField != null) {
                    Log.i(TAG, "Using empty/placeholder field as destination")
                    emptyField
                } else {
                    Log.i(TAG, "Using last editable field as destination")
                    allEditFields.last()
                }
            } else {
                allEditFields.firstOrNull()
            }

            if (destField != null) {
                // Tap the field to activate it (ACTION_FOCUS alone may not work in Uber)
                Log.i(TAG, "Tapping destination field to activate it")
                ActionExecutor.tapNodeCenter(service, destField)
                kotlinx.coroutines.delay(500)

                // Re-fetch the field after tapping (node references can go stale)
                val freshRoot = service.getRootNode() ?: root
                val freshFields = NodeFinder.findAllNodesRecursive(freshRoot) { it.isEditable }
                val activeField = freshFields.find { field ->
                    val text = field.text?.toString() ?: ""
                    text.isEmpty() || text.contains("Where to", ignoreCase = true) ||
                    text.contains("Search", ignoreCase = true) ||
                    text.contains("destination", ignoreCase = true)
                } ?: freshFields.lastOrNull() ?: destField

                ActionExecutor.click(activeField)
                kotlinx.coroutines.delay(300)
                activeField.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS)
                ActionExecutor.clearText(activeField)
                if (ActionExecutor.setTextWithRetrigger(activeField, destination)) {
                    SecureLog.verbose(TAG, "Destination text set: $destination")
                    stepContext.collectedData["uber_dest_typed"] = "true"
                    // Poll for search suggestions instead of fixed delay
                    val pollStart = System.currentTimeMillis()
                    val screenHeight = ActionExecutor.getScreenSize(service).second
                    val freshEditFields = NodeFinder.findAllNodesRecursive(service.getRootNode() ?: root) { it.isEditable }
                    val fieldsBottom = freshEditFields.maxOfOrNull { f ->
                        val r = android.graphics.Rect(); f.getBoundsInScreen(r); r.bottom
                    } ?: (screenHeight * 0.30).toInt()
                    val suggestMinY = fieldsBottom + 20
                    val suggestMaxY = (screenHeight * 0.65).toInt()
                    while (System.currentTimeMillis() - pollStart < 2000) {
                        val pollOcr = ScreenReader.captureAndRead(service)
                        if (pollOcr != null) {
                            val hasSuggestions = pollOcr.blocks.any { block ->
                                val top = block.bounds?.top ?: 0
                                top in suggestMinY..suggestMaxY && block.text.length > 3
                            }
                            if (hasSuggestions) {
                                Log.i(TAG, "Destination suggestions appeared after ${System.currentTimeMillis() - pollStart}ms")
                                break
                            }
                        }
                        kotlinx.coroutines.delay(300)
                    }
                    return@AutomationStep StepResult.Success
                } else {
                    Log.w(TAG, "setText failed — retrying")
                }
            }

            StepResult.Retry("Could not enter destination text")
        }
    )

    private fun selectSearchResult(destination: String) = AutomationStep(
        name = "Select search result",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 10_000,
        delayAfterMs = 1000,
        maxRetries = 4,
        action = { root, stepContext ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // Check if already on ride options with correct destination
            val checkOcr = ScreenReader.captureAndRead(service)
            if (checkOcr != null) {
                val hasPrice = checkOcr.fullText.contains("LKR", true) || checkOcr.fullText.contains("Rs", true)
                val hasVehicle = checkOcr.fullText.contains("Moto", true) ||
                        checkOcr.fullText.contains("Tuk", true) || checkOcr.fullText.contains("Zip", true)
                if (hasPrice && hasVehicle) {
                    // Only skip if destination was explicitly verified or already selected
                    val verified = stepContext.collectedData["destination_verified"] == "true"
                    val selected = stepContext.collectedData["uber_dest_selected"] == "true"
                    if (verified || selected) {
                        Log.i(TAG, "Already on ride options (verified=$verified, selected=$selected) — skipping")
                        return@AutomationStep StepResult.Skip("Already on ride options")
                    }
                    // For Plus Codes, the resolved address won't contain the code text,
                    // but if we're on ride options it's correct (we just typed it)
                    if (isPlusCode(destination)) {
                        Log.i(TAG, "On ride options with Plus Code destination — accepting")
                        stepContext.collectedData["uber_dest_selected"] = "true"
                        return@AutomationStep StepResult.Skip("Already on ride options (Plus Code)")
                    }
                    // Check if destination words match screen
                    val destWords2 = destination.split(" ").filter { it.length > 2 }
                    val hasCorrectDest = destWords2.any { word ->
                        checkOcr.fullText.contains(word, ignoreCase = true)
                    }
                    if (hasCorrectDest) {
                        Log.i(TAG, "On ride options with correct destination words — accepting")
                        stepContext.collectedData["uber_dest_selected"] = "true"
                        return@AutomationStep StepResult.Skip("Already on ride options with correct destination")
                    }
                    Log.w(TAG, "On ride options but wrong destination — retrying")
                    return@AutomationStep StepResult.Retry("Wrong destination on ride options")
                }
            }

            // Brief pause for the most relevant result to settle at the top
            kotlinx.coroutines.delay(50)
            Log.i(TAG, "Looking for search results...")

            val isPlusCodeDest = isPlusCode(destination)
            val destWords = destination.split(" ").filter { it.length > 2 }
            val screenHeight = ActionExecutor.getScreenSize(service).second
            val resultsMaxY = (screenHeight * 0.65).toInt()

            // Find the bottom of the editable fields so we only tap search results BELOW them.
            // This avoids tapping the text field itself when OCR picks up the typed text.
            val editableFields = NodeFinder.findAllNodesRecursive(root) { it.isEditable }
            val fieldsBottomY = editableFields.maxOfOrNull { field ->
                val rect = android.graphics.Rect()
                field.getBoundsInScreen(rect)
                rect.bottom
            } ?: (screenHeight * 0.30).toInt()
            val resultsMinY = fieldsBottomY + 20 // small gap below fields
            Log.i(TAG, "Search results Y range: $resultsMinY..$resultsMaxY (fields bottom: $fieldsBottomY)")

            // Wait for search results to stabilize (stop changing) before reading.
            // Uber loads results progressively, so early OCR may show stale/partial results.
            val skipTexts = setOf("Pick-up now", "For me", "Search in a different",
                "Plan your trip", "Get more results", "Where to", "Saved places",
                "Set location on map")

            var stableOcr: com.jayathu.automata.engine.OcrResult? = null
            var previousFirstResult: String? = null
            for (attempt in 1..4) {
                val snapshot = ScreenReader.captureAndRead(service)
                if (snapshot != null) {
                    val candidates = snapshot.blocks
                        .filter { block ->
                            val top = block.bounds?.top ?: 0
                            top in resultsMinY..resultsMaxY && block.text.length > 3 &&
                            skipTexts.none { block.text.contains(it, ignoreCase = true) }
                        }
                        .sortedBy { it.bounds?.top ?: Int.MAX_VALUE }
                    val firstText = candidates.firstOrNull()?.text
                    val hasWordMatch = candidates.any { c ->
                        destWords.any { word -> c.text.contains(word, ignoreCase = true) }
                    }
                    Log.i(TAG, "Search stabilization attempt $attempt: first='$firstText', hasWordMatch=$hasWordMatch")

                    if (firstText != null && firstText == previousFirstResult) {
                        stableOcr = snapshot
                        break
                    }
                    // If we found a word match, results are relevant — use immediately
                    if (hasWordMatch && attempt >= 2) {
                        Log.i(TAG, "Found word match for destination — results ready")
                        stableOcr = snapshot
                        break
                    }
                    previousFirstResult = firstText
                    stableOcr = snapshot
                }
                if (attempt < 4) kotlinx.coroutines.delay(1000)
            }

            // Try accessibility — find clickable, NON-editable results matching destination.
            // Skip this for Plus Codes: we can't reliably distinguish search results from
            // UI buttons (like "Pick-up now") without word matching, so go straight to OCR
            // which has proper Y-range filtering.
            if (!isPlusCodeDest) {
                val clickableResults = NodeFinder.findAllNodesRecursive(root) {
                    it.isClickable && !it.isEditable && it.text != null && it.text.toString().length > 3
                }

                for (node in clickableResults) {
                    Log.i(TAG, "Clickable node: '${node.text}' editable=${node.isEditable}")
                }

                val uiTexts = setOf("Where to?", "Pick-up now", "For me",
                    "Plan your trip", "Saved places", "Search in a different",
                    "Get more results", "Set location on map")
                val matchingResult = clickableResults.find { node ->
                    val text = node.text.toString()
                    destWords.any { word -> text.contains(word, ignoreCase = true) } &&
                    uiTexts.none { text.contains(it, ignoreCase = true) }
                }

                if (matchingResult != null) {
                    Log.i(TAG, "Clicking matching result via accessibility: ${matchingResult.text}")
                    if (ActionExecutor.click(matchingResult)) {
                        stepContext.collectedData["uber_dest_selected"] = "true"
                        return@AutomationStep StepResult.Success
                    }
                }
            }

            // OCR approach — tap the search result by coordinates.
            val ocr = stableOcr
            if (ocr != null) {
                SecureLog.verbose(TAG, "Search results OCR: ${ocr.fullText.take(500)}")

                // Log all blocks with bounds for debugging
                for (block in ocr.blocks) {
                    if (block.bounds != null) {
                        Log.i(TAG, "OCR block: '${block.text.take(60)}' at Y=${block.bounds!!.top}-${block.bounds!!.bottom}")
                    }
                }

                // Filter to result candidates below search fields, above keyboard
                val resultCandidates = ocr.blocks
                    .filter { block ->
                        val top = block.bounds?.top ?: 0
                        top in resultsMinY..resultsMaxY && block.text.length > 3 &&
                        skipTexts.none { block.text.contains(it, ignoreCase = true) }
                    }
                    .sortedBy { it.bounds?.top ?: Int.MAX_VALUE }

                // Tap on the LEFT side of search results to avoid hitting the
                // "Saved places" button on the right side of the row.
                val leftTapX = ActionExecutor.getScreenSize(service).first * 0.25f

                // Strategy 1: Match by destination words (most reliable)
                for (word in destWords) {
                    val match = resultCandidates.find { it.text.contains(word, ignoreCase = true) }
                    if (match?.bounds != null) {
                        val b = match.bounds!!
                        Log.i(TAG, "Tapping result matching '$word': '${match.text}' at (left, ${b.centerY()})")
                        ActionExecutor.tapAtCoordinates(service, leftTapX, b.centerY().toFloat())
                        stepContext.collectedData["uber_dest_selected"] = "true"
                        return@AutomationStep StepResult.Success
                    }
                }

                // Strategy 2: Find the distance line (e.g. "6.9 mi 72 Bauddhaloka Mawatha")
                val distanceBlock = resultCandidates.find { block ->
                    block.text.contains(Regex("\\d+\\.?\\d*\\s*mi\\b"))
                }
                if (distanceBlock?.bounds != null) {
                    val b = distanceBlock.bounds!!
                    Log.i(TAG, "Tapping distance/address line via OCR: '${distanceBlock.text}' at (left, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, leftTapX, b.centerY().toFloat())
                    stepContext.collectedData["uber_dest_selected"] = "true"
                    return@AutomationStep StepResult.Success
                }

                // Strategy 3: Tap first result if it's a Plus Code destination (the app
                // resolves it to an address that won't match the Plus Code words), or if
                // the result looks like an actual search result.
                val firstResult = resultCandidates.firstOrNull()
                if (firstResult?.bounds != null) {
                    val looksLikeResult = isPlusCodeDest ||
                            firstResult.text.contains(Regex("\\d+\\.?\\d*\\s*mi\\b")) ||
                            destWords.any { word -> firstResult.text.contains(word, ignoreCase = true) }
                    if (looksLikeResult) {
                        val b = firstResult.bounds!!
                        Log.i(TAG, "Tapping first result (plusCode=$isPlusCodeDest): '${firstResult.text}'")
                        ActionExecutor.tapAtCoordinates(service, leftTapX, b.centerY().toFloat())
                        stepContext.collectedData["uber_dest_selected"] = "true"
                        return@AutomationStep StepResult.Success
                    } else {
                        Log.w(TAG, "First result '${firstResult.text}' doesn't look like a search result — skipping blind tap")
                    }
                }
            }

            StepResult.Retry("No search results found")
        }
    )

    /**
     * Wait for ride options screen (shows Tuk, Moto, Zip with prices).
     */
    private fun waitForRideOptions() = AutomationStep(
        name = "Wait for ride options",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 30_000,
        maxRetries = 15,
        action = { _, stepContext ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                SecureLog.verbose(TAG, "Checking for ride options: ${ocr.fullText.take(400)}")

                val pricePattern = Regex("""(?:LKR|[Rr]s\.?)\s*(\d[\d,.]*)""", RegexOption.IGNORE_CASE)
                val hasPrice = pricePattern.containsMatchIn(ocr.fullText)
                val hasVehicle = ocr.fullText.contains("Tuk", ignoreCase = true) ||
                        ocr.fullText.contains("Moto", ignoreCase = true) ||
                        ocr.fullText.contains("Zip", ignoreCase = true)

                if (hasPrice && hasVehicle) {
                    // Stability check: take a second read and confirm prices match
                    val firstPrices = pricePattern.findAll(ocr.fullText).map { it.groupValues[1] }.toList()
                    kotlinx.coroutines.delay(300)
                    val ocr2 = ScreenReader.captureAndRead(service)
                    if (ocr2 != null) {
                        val secondPrices = pricePattern.findAll(ocr2.fullText).map { it.groupValues[1] }.toList()
                        if (firstPrices == secondPrices) {
                            Log.i(TAG, "Ride options stable! Prices match across two reads: $firstPrices")
                            return@AutomationStep StepResult.Success
                        }
                        Log.i(TAG, "Prices changed between reads ($firstPrices → $secondPrices), waiting to stabilize")
                        return@AutomationStep StepResult.Retry("Prices still loading")
                    }
                    // Second read failed, trust first
                    Log.i(TAG, "Ride options detected (single read)")
                    return@AutomationStep StepResult.Success
                }

                // Fare-hidden state: ride options screen is clearly up (vehicle + "Choose" button
                // or "Gathering options" placeholder) but Uber hasn't populated prices. After a
                // few waits, proceed so readPrice can run — it will trigger the booking fallback.
                val hasChooseButton = ocr.fullText.contains("Choose", ignoreCase = true)
                val isGatheringOptions = ocr.fullText.contains("Gathering options", ignoreCase = true)
                if (hasVehicle && (hasChooseButton || isGatheringOptions)) {
                    val count = (stepContext.collectedData["ride_options_no_price_count"]?.toIntOrNull() ?: 0) + 1
                    stepContext.collectedData["ride_options_no_price_count"] = count.toString()
                    if (count >= 4) {
                        Log.w(TAG, "Ride options visible but no prices after $count waits — proceeding to readPrice (fallback will handle)")
                        return@AutomationStep StepResult.Success
                    }
                    Log.i(TAG, "Ride options visible without prices (retry $count/4, hasChoose=$hasChooseButton, gathering=$isGatheringOptions)")
                    return@AutomationStep StepResult.Retry("Waiting for Uber to populate prices")
                }

                Log.i(TAG, "Not ride options yet. hasPrice=$hasPrice hasVehicle=$hasVehicle")
            }

            StepResult.Retry("Ride options not visible yet")
        }
    )

    /**
     * Read price from the ride options screen.
     * Uber shows prices per ride type — match by proximity to ride type label.
     */
    private fun readPrice(uberRideType: String) = AutomationStep(
        name = "Read Uber price ($uberRideType)",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 15_000,
        maxRetries = 7,
        action = { _, stepContext ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // Simple approach: find the ride type label (e.g. "Tuk") in OCR,
            // then grab the price on the same row (closest Y-center).
            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                SecureLog.verbose(TAG, "Price reading OCR: ${ocr.fullText.take(500)}")

                // Try to find the ride type label — also check intercity variant
                val intercityVariant = "$uberRideType Intercity"
                var rideTypeBlocks = ScreenReader.findTextBlocks(ocr, uberRideType)
                var matchedLabel = uberRideType

                // If exact match not found, try the intercity variant
                if (rideTypeBlocks.isEmpty() || rideTypeBlocks.first().bounds == null) {
                    val intercityBlocks = ScreenReader.findTextBlocks(ocr, intercityVariant)
                    if (intercityBlocks.isNotEmpty() && intercityBlocks.first().bounds != null) {
                        rideTypeBlocks = intercityBlocks
                        matchedLabel = intercityVariant
                        Log.i(TAG, "Using intercity variant: $intercityVariant")
                    }
                }

                // If still not found, try partial match (OCR might read "TukIntercity" without space)
                if (rideTypeBlocks.isEmpty() || rideTypeBlocks.first().bounds == null) {
                    val partialMatch = ocr.blocks.filter { block ->
                        block.text.contains(uberRideType, ignoreCase = true) && block.bounds != null
                    }
                    if (partialMatch.isNotEmpty()) {
                        rideTypeBlocks = partialMatch
                        matchedLabel = partialMatch.first().text
                        Log.i(TAG, "Partial match found: '$matchedLabel'")
                    }
                }

                if (rideTypeBlocks.isEmpty() || rideTypeBlocks.first().bounds == null) {
                    // Detect what ride types ARE available to give a helpful error
                    val availableTypes = ALL_RIDE_TYPES.filter { type ->
                        ocr.blocks.any { block ->
                            block.text.contains(type, ignoreCase = true)
                        }
                    }
                    val retryCount = stepContext.collectedData["price_retry_count"]?.toIntOrNull() ?: 0
                    stepContext.collectedData["price_retry_count"] = (retryCount + 1).toString()

                    // Uber's ride-options sheet sometimes opens half-collapsed, hiding
                    // all rows except Moto. Try expanding it once before giving up so
                    // the requested ride type's label can appear.
                    if (stepContext.collectedData["uber_sheet_expanded"] != "true") {
                        stepContext.collectedData["uber_sheet_expanded"] = "true"
                        Log.i(TAG, "'$uberRideType' label not visible — expanding ride options sheet")
                        expandRideOptionsSheet(service)
                        return@AutomationStep StepResult.Retry("Expanded ride options sheet")
                    }

                    if (retryCount >= 5 && availableTypes.isNotEmpty()) {
                        // We've tried enough — the ride type genuinely isn't available
                        val available = availableTypes.joinToString(", ")
                        Log.w(TAG, "'$uberRideType' not available. Available: $available")
                        return@AutomationStep StepResult.Failure(
                            "RIDE_TYPE_UNAVAILABLE:$uberRideType:$available"
                        )
                    }

                    Log.w(TAG, "Ride type '$uberRideType' not found in OCR (retry $retryCount, available: ${availableTypes.joinToString()})")
                    return@AutomationStep StepResult.Retry("Ride type label not visible")
                }
                val rideBounds = rideTypeBlocks.first().bounds!!
                Log.i(TAG, "Ride type '$uberRideType' found at Y=${rideBounds.centerY()}")

                // Collect all prices with their positions
                val pricePattern = Regex("""(?:LKR|[Rr]s\.?)\s*(\d[\d,.]*)""", RegexOption.IGNORE_CASE)
                val allPrices = mutableListOf<Triple<String, Rect?, String>>() // price, bounds, rawText

                for (block in ocr.blocks) {
                    val text = block.text
                    val match = pricePattern.find(text)
                        ?: run {
                            val cleaned = text.replace(Regex("(?<=\\d)[lI](?=\\d)")) { "1" }
                                .replace(Regex("(?<=\\d)O(?=\\d)")) { "0" }
                            pricePattern.find(cleaned)
                        }
                    if (match != null) {
                        val rawPrice = ScreenReader.sanitizePrice(match.groupValues[1])
                        val price = normalizePrice(rawPrice)
                        allPrices.add(Triple(price, block.bounds, text))
                        SecureLog.i(TAG, "Found price: LKR $price at Y=${block.bounds?.centerY()} (raw: '$text')")
                    }
                }

                // Shared helper: track persistent missing-price retries and trigger the
                // booking-flow fallback once we've waited long enough for Uber to populate the fare.
                fun missingPriceResult(reason: String): StepResult {
                    val count = (stepContext.collectedData["price_missing_count"]?.toIntOrNull() ?: 0) + 1
                    stepContext.collectedData["price_missing_count"] = count.toString()
                    return if (count >= 5) {
                        Log.w(TAG, "Price missing after $count retries ($reason) — triggering Uber booking fallback")
                        stepContext.collectedData["uber_price_fallback_needed"] = uberRideType
                        StepResult.Success
                    } else {
                        Log.w(TAG, "Price missing (retry $count/5): $reason")
                        StepResult.Retry(reason)
                    }
                }

                if (allPrices.isEmpty()) {
                    return@AutomationStep missingPriceResult("No prices visible")
                }

                // Pick the price whose Y-center is closest to the ride type label.
                // This grabs the price on the same row as "Tuk"/"Zip"/"Moto".
                val matched = allPrices.minByOrNull { (_, bounds, _) ->
                    if (bounds != null) {
                        kotlin.math.abs(bounds.centerY() - rideBounds.centerY())
                    } else Int.MAX_VALUE
                }!!

                // If the closest price is in a different row, this ride type has no price shown.
                val yDistance = matched.second?.let {
                    kotlin.math.abs(it.centerY() - rideBounds.centerY())
                } ?: Int.MAX_VALUE
                val maxRowDistance = (rideBounds.height() * 1.5f).toInt().coerceAtLeast(80)
                if (yDistance > maxRowDistance) {
                    return@AutomationStep missingPriceResult(
                        "Closest price too far from '$uberRideType' label (Δy=$yDistance > $maxRowDistance)"
                    )
                }
                val price = matched.first
                SecureLog.i(TAG, "Matched price for '$uberRideType': LKR $price " +
                        "(Y-distance=${matched.second?.let { kotlin.math.abs(it.centerY() - rideBounds.centerY()) }}, " +
                        "raw: '${matched.third}')")

                // Stability check: confirm price with a second read
                kotlinx.coroutines.delay(300)
                val ocr2 = ScreenReader.captureAndRead(service)
                if (ocr2 != null) {
                    val secondPrices = mutableListOf<Triple<String, Rect?, String>>()
                    for (block in ocr2.blocks) {
                        val text = block.text
                        val m = pricePattern.find(text)
                            ?: run {
                                val cleaned = text.replace(Regex("(?<=\\d)[lI](?=\\d)")) { "1" }
                                    .replace(Regex("(?<=\\d)O(?=\\d)")) { "0" }
                                pricePattern.find(cleaned)
                            }
                        if (m != null) {
                            val rp = ScreenReader.sanitizePrice(m.groupValues[1])
                            secondPrices.add(Triple(normalizePrice(rp), block.bounds, text))
                        }
                    }
                    val rideTypeBlocks2 = ScreenReader.findTextBlocks(ocr2, uberRideType)
                    if (rideTypeBlocks2.isNotEmpty() && rideTypeBlocks2.first().bounds != null && secondPrices.isNotEmpty()) {
                        val rideBounds2 = rideTypeBlocks2.first().bounds!!
                        val matched2 = secondPrices.minByOrNull { (_, bounds, _) ->
                            if (bounds != null) kotlin.math.abs(bounds.centerY() - rideBounds2.centerY()) else Int.MAX_VALUE
                        }!!
                        if (matched2.first != price) {
                            Log.w(TAG, "Price changed between reads: $price → ${matched2.first}, retrying")
                            return@AutomationStep StepResult.Retry("Price unstable")
                        }
                        SecureLog.i(TAG, "Price confirmed stable: LKR $price")
                    }
                }

                // Also grab ETA on the same row
                val etaPattern = Regex("""(\d+)\s*min""", RegexOption.IGNORE_CASE)
                val allEtas = mutableListOf<Pair<Int, Rect?>>()
                for (block in ocr.blocks) {
                    val etaMatch = etaPattern.find(block.text)
                    if (etaMatch != null) {
                        val minutes = etaMatch.groupValues[1].toIntOrNull()
                        if (minutes != null) allEtas.add(minutes to block.bounds)
                    }
                }
                if (allEtas.isNotEmpty()) {
                    val eta = allEtas.minByOrNull { (_, bounds) ->
                        if (bounds != null) kotlin.math.abs(bounds.centerY() - rideBounds.centerY())
                        else Int.MAX_VALUE
                    }?.first
                    if (eta != null) {
                        stepContext.collectedData["uber_eta"] = eta.toString()
                        Log.i(TAG, "Uber ETA for $uberRideType: $eta min")
                    }
                }

                return@AutomationStep StepResult.SuccessWithData("uber_price", price)
            }

            StepResult.Retry("Could not capture screen")
        }
    )

    /**
     * Tap the ride type label (Moto, Tuk, Zip) to select it.
     * Uses OCR coordinate tap (accessibility clicks often don't register on Uber's custom views).
     * Verifies selection by checking that "Choose [type]" button appears.
     */
    private fun selectRideType(uberRideType: String) = AutomationStep(
        name = "Select ride type: $uberRideType",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 20_000,
        delayAfterMs = 2000,
        maxRetries = 10,
        action = { _, stepContext ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                SecureLog.verbose(TAG, "Ride options screen: ${ocr.fullText.take(400)}")

                // Check if already selected (Choose button shows our type or intercity variant)
                val chooseText = "Choose $uberRideType"
                val chooseIntercity = "Choose $uberRideType Intercity"
                if (ocr.fullText.contains(chooseText, ignoreCase = true) ||
                    ocr.fullText.contains(chooseIntercity, ignoreCase = true)) {
                    Log.i(TAG, "Ride type already selected")
                    return@AutomationStep StepResult.Success
                }

                // Try exact match first, then intercity variant, then partial match
                val intercityVariant = "$uberRideType Intercity"
                var blocks = ScreenReader.findTextBlocks(ocr, uberRideType)
                var tappingLabel = uberRideType

                if (blocks.isEmpty() || blocks.first().bounds == null) {
                    val intercityBlocks = ScreenReader.findTextBlocks(ocr, intercityVariant)
                    if (intercityBlocks.isNotEmpty() && intercityBlocks.first().bounds != null) {
                        blocks = intercityBlocks
                        tappingLabel = intercityVariant
                    }
                }

                // Partial match (OCR might concatenate words)
                if (blocks.isEmpty() || blocks.first().bounds == null) {
                    val partialMatch = ocr.blocks.filter { block ->
                        block.text.contains(uberRideType, ignoreCase = true) && block.bounds != null
                    }
                    if (partialMatch.isNotEmpty()) {
                        blocks = partialMatch
                        tappingLabel = partialMatch.first().text
                    }
                }

                // Prefix match — if the row is only partially visible at the
                // bottom of the sheet (e.g. "Zi" for "Zip") the two branches
                // above miss because `text.contains("Zip")` is false. Try
                // progressively shorter prefixes of the ride-type name down
                // to 2 chars. Only kicks in for ride types with 3+ chars so
                // we don't false-match on single-letter noise.
                if ((blocks.isEmpty() || blocks.first().bounds == null) &&
                    uberRideType.length >= 3
                ) {
                    for (len in (uberRideType.length - 1) downTo 2) {
                        val prefix = uberRideType.substring(0, len)
                        val prefixMatch = ocr.blocks.filter { block ->
                            val t = block.text.trim()
                            t.startsWith(prefix, ignoreCase = true) && block.bounds != null
                        }
                        if (prefixMatch.isNotEmpty()) {
                            blocks = prefixMatch
                            tappingLabel = "${prefixMatch.first().text} (prefix='$prefix')"
                            Log.i(TAG, "Ride-type prefix match: '$prefix' → '${prefixMatch.first().text}'")
                            break
                        }
                    }
                }

                if (blocks.isNotEmpty() && blocks.first().bounds != null) {
                    val b = blocks.first().bounds!!
                    Log.i(TAG, "Tapping ride type '$tappingLabel' via OCR at (${b.centerX()}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())

                    // Verify selection worked
                    kotlinx.coroutines.delay(1500)
                    val afterOcr = ScreenReader.captureAndRead(service)
                    if (afterOcr != null && (
                        afterOcr.fullText.contains("Choose", ignoreCase = true) &&
                        afterOcr.fullText.contains(uberRideType, ignoreCase = true))) {
                        Log.i(TAG, "Selection confirmed for '$tappingLabel'")
                        return@AutomationStep StepResult.Success
                    }

                    Log.w(TAG, "Tapped '$tappingLabel' but Choose button not visible yet")
                    return@AutomationStep StepResult.Retry("Selection not confirmed")
                }

                // Ride type not found — check what's available
                val retryCount = stepContext.collectedData["select_retry_count"]?.toIntOrNull() ?: 0
                stepContext.collectedData["select_retry_count"] = (retryCount + 1).toString()

                if (retryCount >= 4) {
                    val availableTypes = ALL_RIDE_TYPES.filter { type ->
                        ocr.blocks.any { block -> block.text.contains(type, ignoreCase = true) }
                    }
                    if (availableTypes.isNotEmpty()) {
                        val available = availableTypes.joinToString(", ")
                        Log.w(TAG, "'$uberRideType' not available. Available: $available")
                        return@AutomationStep StepResult.Failure(
                            "RIDE_TYPE_UNAVAILABLE:$uberRideType:$available"
                        )
                    }
                }
            }

            StepResult.Retry("Could not find ride type '$uberRideType'")
        }
    )

    /**
     * Tap the "Choose [type]" button (e.g. "Choose Moto") to confirm booking.
     * Robust across Uber label variants and half-collapsed bottom sheets.
     */
    private fun tapChooseRide(uberRideType: String) = AutomationStep(
        name = "Tap Choose $uberRideType",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 15_000,
        delayAfterMs = 2000,
        maxRetries = 5,
        action = { root, ctx ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // Uber A/Bs button labels — cover the ones seen in the wild.
            val candidates = listOf(
                "Choose $uberRideType",
                "Confirm $uberRideType",
                "Book $uberRideType",
                "Request $uberRideType",
                "Choose $uberRideType ride",
                "Choose a trip"
            )

            // Accessibility first — try every candidate before falling to OCR.
            for (label in candidates) {
                val node = NodeFinder.findByText(root, label, exact = true)
                    ?: NodeFinder.findByText(root, label)
                if (node != null) {
                    Log.i(TAG, "Tapping '$label' via accessibility")
                    if (ActionExecutor.click(node)) {
                        return@AutomationStep StepResult.Success
                    }
                }
            }

            // OCR fallback — search by candidate labels, then by prefix.
            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                for (label in candidates) {
                    val blocks = ScreenReader.findTextBlocks(ocr, label)
                    if (blocks.isNotEmpty() && blocks.first().bounds != null) {
                        val b = blocks.first().bounds!!
                        Log.i(TAG, "Tapping '$label' via OCR at (${b.centerX()}, ${b.centerY()})")
                        ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                        return@AutomationStep StepResult.Success
                    }
                }
                // Last-resort prefix match: any block starting with "Choose",
                // "Confirm", "Book", or "Request" and mentioning the ride type.
                val prefixes = listOf("Choose", "Confirm", "Book", "Request")
                val prefixMatch = ocr.blocks.firstOrNull { block ->
                    val t = block.text.trim()
                    val matchesPrefix = prefixes.any { p -> t.startsWith(p, ignoreCase = true) }
                    val mentionsRide = t.contains(uberRideType, ignoreCase = true)
                    matchesPrefix && mentionsRide && block.bounds != null
                }
                if (prefixMatch?.bounds != null) {
                    val b = prefixMatch.bounds!!
                    Log.i(TAG, "Tapping prefix match '${prefixMatch.text}' via OCR at (${b.centerX()}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                    return@AutomationStep StepResult.Success
                }
            }

            // Bottom sheet may be half-collapsed. Allow up to 3 expansion
            // attempts — one expansion isn't always enough (Uber sometimes
            // re-collapses on ride-type change, or the first swipe lands in
            // the middle instead of fully expanded).
            val expandCount = ctx.collectedData["uber_choose_expand_count"]?.toIntOrNull() ?: 0
            if (expandCount < 3) {
                ctx.collectedData["uber_choose_expand_count"] = (expandCount + 1).toString()
                Log.i(TAG, "'Choose $uberRideType' not visible — expanding ride options sheet (attempt ${expandCount + 1}/3)")
                expandRideOptionsSheet(service)
                return@AutomationStep StepResult.Retry("Expanded ride options sheet")
            }

            StepResult.Retry("Could not find 'Choose $uberRideType' button")
        }
    )

    /**
     * Ensures we're on the ride options screen. If Uber shows the home screen
     * instead of remembering ride options, navigates through the full search flow.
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
                val hasPrice = ocr.fullText.contains("LKR", true) || ocr.fullText.contains("Rs", true)
                val hasVehicle = ocr.fullText.contains("Moto", true) ||
                        ocr.fullText.contains("Tuk", true) || ocr.fullText.contains("Zip", true)
                if (hasPrice && hasVehicle) {
                    Log.i(TAG, "Already on ride options screen")
                    return@AutomationStep StepResult.Success
                }
                Log.i(TAG, "Not on ride options, navigating from home screen...")
                Log.i(TAG, "Current screen: ${ocr.fullText.take(200)}")
            }

            // Step 1: Tap "Where to?"
            val whereNode = NodeFinder.findByText(root, WHERE_TO_TEXT)
            if (whereNode != null) {
                Log.i(TAG, "Tapping 'Where to?' via accessibility")
                ActionExecutor.click(whereNode)
            } else if (ocr != null) {
                val blocks = ScreenReader.findTextBlocks(ocr, "Where to")
                if (blocks.isNotEmpty() && blocks.first().bounds != null) {
                    val b = blocks.first().bounds!!
                    Log.i(TAG, "Tapping 'Where to?' via OCR")
                    ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                }
            }
            kotlinx.coroutines.delay(2000)

            // Step 2: Enter pickup address if provided
            if (pickupAddress.isNotBlank()) {
                val freshRoot1 = service.getRootNode() ?: root
                val fields1 = NodeFinder.findAllNodesRecursive(freshRoot1) { it.isEditable }
                val pickupField = fields1.firstOrNull()
                if (pickupField != null) {
                    Log.i(TAG, "Entering pickup: $pickupAddress")
                    ActionExecutor.click(pickupField)
                    kotlinx.coroutines.delay(300)
                    pickupField.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS)
                    ActionExecutor.clearText(pickupField)
                    ActionExecutor.setTextWithRetrigger(pickupField, pickupAddress)
                    kotlinx.coroutines.delay(1500)

                    // Select pickup result
                    val pickupOcr = ScreenReader.captureAndRead(service)
                    if (pickupOcr != null) {
                        val pickupWords = pickupAddress.split(" ").filter { it.length > 2 }
                        val skipTexts = setOf("Pick-up now", "For me", "Search in a different", "Plan your trip", "Where to")
                        val screenSize = ActionExecutor.getScreenSize(service)
                        val maxY = (screenSize.second * 0.65).toInt()
                        val editFields1 = NodeFinder.findAllNodesRecursive(service.getRootNode() ?: root) { it.isEditable }
                        val fieldsBot1 = editFields1.maxOfOrNull { f ->
                            val r = android.graphics.Rect(); f.getBoundsInScreen(r); r.bottom
                        } ?: (screenSize.second * 0.30).toInt()
                        val minY = fieldsBot1 + 20
                        val candidates = pickupOcr.blocks.filter { block ->
                            val top = block.bounds?.top ?: 0
                            top in minY..maxY && block.text.length > 3 &&
                            skipTexts.none { block.text.contains(it, true) }
                        }.sortedBy { it.bounds?.top ?: Int.MAX_VALUE }

                        val match = pickupWords.firstNotNullOfOrNull { word ->
                            candidates.find { it.text.contains(word, true) }
                        } ?: candidates.firstOrNull()

                        if (match?.bounds != null) {
                            Log.i(TAG, "Selecting pickup result: '${match.text}'")
                            ActionExecutor.tapAtCoordinates(service, ActionExecutor.screenCenterX(service), match.bounds!!.centerY().toFloat())
                            kotlinx.coroutines.delay(2500)

                            // After selecting pickup, Uber may auto-navigate to ride options
                            // with a cached destination. Check and navigate back if needed.
                            val afterPickupOcr = ScreenReader.captureAndRead(service)
                            if (afterPickupOcr != null) {
                                val hasPrice = afterPickupOcr.fullText.contains("LKR", true) || afterPickupOcr.fullText.contains("Rs", true)
                                val hasVehicle = afterPickupOcr.fullText.contains("Moto", true) ||
                                        afterPickupOcr.fullText.contains("Tuk", true) || afterPickupOcr.fullText.contains("Zip", true)
                                if (hasPrice && hasVehicle) {
                                    Log.i(TAG, "Uber auto-navigated to ride options after pickup — tapping route to edit destination")
                                    val routeBlocks = afterPickupOcr.blocks.filter { block ->
                                        val top = block.bounds?.top ?: 0
                                        top in 50..350 && block.text.length > 3
                                    }
                                    val routeBlock = routeBlocks.lastOrNull { it.bounds != null }
                                    if (routeBlock?.bounds != null) {
                                        ActionExecutor.tapAtCoordinates(service, routeBlock.bounds!!.centerX().toFloat(), routeBlock.bounds!!.centerY().toFloat())
                                    } else {
                                        ActionExecutor.tapAtCoordinates(service, ActionExecutor.screenCenterX(service), ActionExecutor.getScreenSize(service).second * 0.085f)
                                    }
                                    kotlinx.coroutines.delay(2000)
                                }
                            }
                        }
                    }
                }
            }

            // Step 3: Enter destination
            val freshRoot2 = service.getRootNode() ?: root
            val fields2 = NodeFinder.findAllNodesRecursive(freshRoot2) { it.isEditable }
            val destField = if (fields2.size >= 2) {
                fields2.find { f ->
                    val t = f.text?.toString() ?: ""
                    t.isEmpty() || t.contains("Where to", true) || t.contains("Search", true)
                } ?: fields2.last()
            } else fields2.firstOrNull()

            if (destField != null) {
                Log.i(TAG, "Entering destination: $destination")
                ActionExecutor.click(destField)
                kotlinx.coroutines.delay(300)
                destField.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS)
                ActionExecutor.clearText(destField)
                ActionExecutor.setTextWithRetrigger(destField, destination)
                kotlinx.coroutines.delay(1500)
            } else {
                Log.w(TAG, "No editable field found for destination")
                return@AutomationStep StepResult.Retry("No destination field found")
            }

            // Step 4: Select destination result
            val destOcr = ScreenReader.captureAndRead(service)
            if (destOcr != null) {
                val destWords = destination.split(" ").filter { it.length > 2 }
                val skipTexts = setOf("Pick-up now", "For me", "Search in a different", "Plan your trip", "Where to")
                val screenSize2 = ActionExecutor.getScreenSize(service)
                val maxY2 = (screenSize2.second * 0.65).toInt()
                val editFields2 = NodeFinder.findAllNodesRecursive(service.getRootNode() ?: root) { it.isEditable }
                val fieldsBot2 = editFields2.maxOfOrNull { f ->
                    val r = android.graphics.Rect(); f.getBoundsInScreen(r); r.bottom
                } ?: (screenSize2.second * 0.30).toInt()
                val minY2 = fieldsBot2 + 20
                val candidates = destOcr.blocks.filter { block ->
                    val top = block.bounds?.top ?: 0
                    top in minY2..maxY2 && block.text.length > 3 &&
                    skipTexts.none { block.text.contains(it, true) }
                }.sortedBy { it.bounds?.top ?: Int.MAX_VALUE }

                // Try word match, then distance pattern, then first result
                val wordMatch = destWords.firstNotNullOfOrNull { word ->
                    candidates.find { it.text.contains(word, true) }
                }
                val distMatch = candidates.find { it.text.contains(Regex("\\d+\\.?\\d*\\s*mi\\b")) }
                val match = wordMatch ?: distMatch ?: candidates.firstOrNull()

                if (match?.bounds != null) {
                    Log.i(TAG, "Selecting destination result: '${match.text}'")
                    ActionExecutor.tapAtCoordinates(service, ActionExecutor.screenCenterX(service), match.bounds!!.centerY().toFloat())
                } else {
                    Log.w(TAG, "No destination results found")
                    return@AutomationStep StepResult.Retry("No destination results")
                }
            }

            // Step 5: Wait for ride options to load
            kotlinx.coroutines.delay(2000)
            val finalOcr = ScreenReader.captureAndRead(service)
            if (finalOcr != null) {
                val hasPrice = finalOcr.fullText.contains("LKR", true) || finalOcr.fullText.contains("Rs", true)
                val hasVehicle = finalOcr.fullText.contains("Moto", true) ||
                        finalOcr.fullText.contains("Tuk", true) || finalOcr.fullText.contains("Zip", true)
                if (hasPrice && hasVehicle) {
                    Log.i(TAG, "Ride options loaded after navigation")
                    return@AutomationStep StepResult.Success
                }
            }

            StepResult.Retry("Ride options not loaded after navigation")
        }
    )

    /**
     * Handle the intercity trip type selection prompt.
     * For long-distance routes, after tapping "Choose [type] Intercity", Uber asks
     * whether to book a one-way or round trip. Always selects one-way and taps Continue.
     * Skips if the prompt doesn't appear (non-intercity routes).
     */
    private fun handleIntercityTripPrompt() = AutomationStep(
        name = "Handle intercity trip prompt (if any)",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 10_000,
        delayAfterMs = 1000,
        maxRetries = 3,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            var ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                Log.i(TAG, "Intercity prompt check: ${ocr.fullText.take(400)}")

                // If the Automata comparison overlay is blocking the screen, dismiss it first.
                // The overlay shows "Booking [app]" with a "Close" button.
                val hasOverlay = ocr.fullText.contains("Booking", ignoreCase = true) &&
                        ocr.fullText.contains("Close", ignoreCase = true) &&
                        (ocr.fullText.contains("save Rs", ignoreCase = true) ||
                                ocr.fullText.contains("only option", ignoreCase = true))
                if (hasOverlay) {
                    Log.i(TAG, "Comparison overlay detected, dismissing first")
                    val closeNode = NodeFinder.findByText(root, "Close")
                    if (closeNode != null) {
                        ActionExecutor.click(closeNode)
                    } else {
                        val closeBlocks = ScreenReader.findTextBlocks(ocr, "Close")
                        if (closeBlocks.isNotEmpty() && closeBlocks.first().bounds != null) {
                            val b = closeBlocks.first().bounds!!
                            ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                        }
                    }
                    kotlinx.coroutines.delay(500)
                    // Re-read screen after overlay dismissal
                    ocr = ScreenReader.captureAndRead(service)
                    if (ocr != null) {
                        Log.i(TAG, "After overlay dismiss: ${ocr.fullText.take(400)}")
                    }
                }
            }

            if (ocr != null) {
                // Check if we're on the intercity trip selection screen
                val hasSelectOption = ocr.fullText.contains("Select an option", ignoreCase = true)
                val hasOneWay = ocr.fullText.contains("One-way trip", ignoreCase = true) ||
                        ocr.fullText.contains("One way", ignoreCase = true)
                val hasRoundTrip = ocr.fullText.contains("Round trip", ignoreCase = true)
                // Fallback: detect partial text visible even if overlay partially covered the screen
                val hasIntercityHint = ocr.fullText.contains("multiple bookings", ignoreCase = true) ||
                        ocr.fullText.contains("avoid the hassle", ignoreCase = true) ||
                        ocr.fullText.contains("dropped off at", ignoreCase = true)
                val hasContinue = ocr.fullText.contains("Continue", ignoreCase = true)

                if (!hasSelectOption && !hasOneWay && !hasRoundTrip && !(hasIntercityHint && hasContinue)) {
                    Log.i(TAG, "No intercity trip prompt detected, skipping")
                    return@AutomationStep StepResult.Skip("No intercity trip prompt")
                }

                Log.i(TAG, "Intercity trip prompt detected, selecting one-way trip")

                // Always select one-way. Use OCR first — accessibility's substring matching
                // on Uber's custom views can match parent containers (clicking their center
                // hits the wrong option).
                var tappedOption = false

                // OCR first — gives exact text positions
                val blocks = ScreenReader.findTextBlocks(ocr, "One-way trip")
                    .ifEmpty { ScreenReader.findTextBlocks(ocr, "One way") }
                    .ifEmpty { ScreenReader.findTextBlocks(ocr, "Get dropped off") }
                if (blocks.isNotEmpty() && blocks.first().bounds != null) {
                    val b = blocks.first().bounds!!
                    Log.i(TAG, "Tapping 'One-way trip' via OCR at (${b.centerX()}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                    tappedOption = true
                } else {
                    // Accessibility fallback — find the deepest node whose text contains "One-way"
                    // but NOT "Round" to avoid hitting the wrong option
                    val allNodes = NodeFinder.findAllByText(root, "One-way trip")
                    val node = allNodes.firstOrNull { n ->
                        val t = n.text?.toString() ?: ""
                        t.contains("One-way", ignoreCase = true) && !t.contains("Round", ignoreCase = true)
                    } ?: allNodes.firstOrNull()
                    if (node != null) {
                        Log.i(TAG, "Tapping 'One-way trip' via accessibility (text='${node.text}')")
                        ActionExecutor.click(node)
                        tappedOption = true
                    }
                }

                if (!tappedOption) {
                    Log.w(TAG, "Could not find 'One-way trip' to tap, retrying")
                    return@AutomationStep StepResult.Retry("Could not find 'One-way trip'")
                }

                // Small delay for selection to register, then tap Continue
                kotlinx.coroutines.delay(500)
                return@AutomationStep tapContinueButton(service, root)
            }

            Log.i(TAG, "No intercity trip prompt detected, skipping")
            StepResult.Skip("No intercity trip prompt")
        }
    )

    /**
     * Handle the intercity departure time prompt.
     * After selecting one-way/round trip, Uber asks "When do you want to leave?"
     * with "Leave now" and "Reserve a trip" options. Always selects "Leave now".
     * Skips if the prompt doesn't appear (non-intercity routes).
     */
    private fun handleDepartureTimePrompt() = AutomationStep(
        name = "Handle departure time prompt (if any)",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 8_000,
        delayAfterMs = 1000,
        maxRetries = 3,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                Log.i(TAG, "Departure time check: ${ocr.fullText.take(400)}")

                val hasLeaveNow = ocr.fullText.contains("Leave now", ignoreCase = true)
                val hasReserve = ocr.fullText.contains("Reserve a trip", ignoreCase = true) ||
                        ocr.fullText.contains("Reserve", ignoreCase = true)
                val hasWhenLeave = ocr.fullText.contains("want to leave", ignoreCase = true)

                if (!hasLeaveNow && !hasReserve && !hasWhenLeave) {
                    Log.i(TAG, "No departure time prompt detected, skipping")
                    return@AutomationStep StepResult.Skip("No departure time prompt")
                }

                Log.i(TAG, "Departure time prompt detected, selecting 'Leave now'")

                // Use OCR first — accessibility's substring matching on Uber's custom views
                // can match parent containers, clicking their center hits "Reserve" instead.
                var tappedLeaveNow = false

                // OCR first — gives exact text positions
                val blocks = ScreenReader.findTextBlocks(ocr, "Leave now")
                    .ifEmpty { ScreenReader.findTextBlocks(ocr, "Leave Now") }
                if (blocks.isNotEmpty() && blocks.first().bounds != null) {
                    val b = blocks.first().bounds!!
                    Log.i(TAG, "Tapping 'Leave now' via OCR at (${b.centerX()}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                    tappedLeaveNow = true
                } else {
                    // Accessibility fallback — find a node whose text contains "Leave"
                    // but NOT "Reserve" to avoid hitting the wrong radio button
                    val allNodes = NodeFinder.findAllByText(root, "Leave now")
                    val node = allNodes.firstOrNull { n ->
                        val t = n.text?.toString() ?: ""
                        t.contains("Leave", ignoreCase = true) && !t.contains("Reserve", ignoreCase = true)
                    } ?: allNodes.firstOrNull()
                    if (node != null) {
                        Log.i(TAG, "Tapping 'Leave now' via accessibility (text='${node.text}')")
                        ActionExecutor.click(node)
                        tappedLeaveNow = true
                    }
                }

                if (!tappedLeaveNow) {
                    Log.w(TAG, "Could not find 'Leave now' to tap, retrying")
                    return@AutomationStep StepResult.Retry("Could not find 'Leave now'")
                }

                // Tap Continue only after confirming Leave now was tapped
                kotlinx.coroutines.delay(500)
                return@AutomationStep tapContinueButton(service, root)
            }

            Log.i(TAG, "No departure time prompt detected, skipping")
            StepResult.Skip("No departure time prompt")
        }
    )

    /**
     * Tap the "Book intercity trip" button on the trip summary screen.
     * This appears after selecting departure time for intercity routes.
     * Skips if not shown (non-intercity routes).
     * Also handles the return date picker screen (if it somehow appears) by pressing back.
     *
     * IMPORTANT: The previous step taps "Continue" and this screen takes 1-2s to load.
     * If OCR reads too early during the transition, it sees only the status bar and
     * incorrectly skips. We use delayBeforeMs and a short-text guard to handle this.
     */
    private fun tapBookIntercityTrip() = AutomationStep(
        name = "Tap Book intercity trip (if any)",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 15_000,
        delayBeforeMs = 1500,
        delayAfterMs = 2000,
        maxRetries = 5,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                Log.i(TAG, "Book intercity check: ${ocr.fullText.take(500)}")

                // Guard: if OCR text is very short, the screen is still transitioning.
                // Retry instead of making a skip decision on incomplete data.
                val meaningfulText = ocr.fullText.replace(Regex("[\\d:•\\s]+"), "").trim()
                if (meaningfulText.length < 30) {
                    Log.i(TAG, "Screen still loading (text too short: ${meaningfulText.length} chars), retrying")
                    return@AutomationStep StepResult.Retry("Screen still loading")
                }

                // Check if we're already past this screen
                if (ocr.fullText.contains("Confirm pickup", ignoreCase = true) ||
                    ocr.fullText.contains("Confirm pick-up", ignoreCase = true) ||
                    ocr.fullText.contains("Looking for", ignoreCase = true) ||
                    ocr.fullText.contains("Requesting", ignoreCase = true) ||
                    ocr.fullText.contains("For me", ignoreCase = true) ||
                    ocr.fullText.contains("someone else", ignoreCase = true)) {
                    Log.i(TAG, "Already past trip summary, skipping")
                    return@AutomationStep StepResult.Skip("Already past trip summary")
                }

                // Safety net: if the return date picker somehow appeared (e.g., round trip
                // was pre-selected), press back to go back to the trip type screen.
                if (ocr.fullText.contains("want to be back", ignoreCase = true) ||
                    ocr.fullText.contains("return date", ignoreCase = true) ||
                    ocr.fullText.contains("want to come back", ignoreCase = true)) {
                    Log.w(TAG, "Return date picker detected — pressing back to escape")
                    ActionExecutor.pressBack(service)
                    kotlinx.coroutines.delay(500)
                    return@AutomationStep StepResult.Retry("Return date picker appeared, pressing back")
                }

                // Not an intercity route — no intercity-related text at all.
                // Check multiple indicators: "intercity", "trip summary", "Itinerary"
                if (!ocr.fullText.contains("intercity", ignoreCase = true) &&
                    !ocr.fullText.contains("trip summary", ignoreCase = true) &&
                    !ocr.fullText.contains("trip details", ignoreCase = true) &&
                    !ocr.fullText.contains("Itinerary", ignoreCase = true)) {
                    Log.i(TAG, "No intercity trip summary detected, skipping")
                    return@AutomationStep StepResult.Skip("No intercity trip summary")
                }

                // OCR first — look for "Book intercity trip" or partial matches
                val screenHeight = ActionExecutor.getScreenSize(service).second
                val blocks = ScreenReader.findTextBlocks(ocr, "Book intercity trip")
                    .ifEmpty { ScreenReader.findTextBlocks(ocr, "Book intercity") }
                    .ifEmpty { ScreenReader.findTextBlocks(ocr, "Book Intercity") }
                    .ifEmpty {
                        // OCR might split text; find any "Book" in the bottom third of screen
                        ScreenReader.findTextBlocks(ocr, "Book")
                            .filter { block ->
                                val y = block.bounds?.centerY() ?: 0
                                y > screenHeight * 2 / 3
                            }
                    }
                if (blocks.isNotEmpty() && blocks.first().bounds != null) {
                    val b = blocks.first().bounds!!
                    Log.i(TAG, "Tapping 'Book intercity trip' via OCR at (${b.centerX()}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                    return@AutomationStep StepResult.Success
                }

                // Accessibility fallback — try multiple text patterns
                val node = NodeFinder.findByText(root, "Book intercity trip")
                    ?: NodeFinder.findByText(root, "Book intercity")
                    ?: NodeFinder.findByText(root, "Book Intercity")
                    ?: run {
                        // Look for any clickable "Book" node in the bottom half
                        val allBookNodes = NodeFinder.findAllByText(root, "Book")
                        allBookNodes.firstOrNull { n ->
                            val rect = Rect()
                            n.getBoundsInScreen(rect)
                            rect.centerY() > screenHeight / 2
                        }
                    }
                if (node != null) {
                    Log.i(TAG, "Tapping 'Book intercity trip' via accessibility (text='${node.text}')")
                    if (ActionExecutor.click(node)) {
                        return@AutomationStep StepResult.Success
                    }
                }

                Log.w(TAG, "Intercity text found but button not located, retrying")
            }

            StepResult.Retry("Waiting for trip summary screen")
        }
    )

    /**
     * Handle "Is this trip for you or someone else?" prompt.
     * If far from pickup, Uber asks this. Tap "For me" or skip if not shown.
     */
    private fun handleForMePrompt() = AutomationStep(
        name = "Handle 'For me' prompt (if any)",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 8_000,
        delayAfterMs = 1500,
        maxRetries = 2,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                Log.i(TAG, "For-me check OCR: ${ocr.fullText.take(300)}")

                // Check if we're already past this (confirm pickup or requesting)
                if (ocr.fullText.contains("Confirm", ignoreCase = true) ||
                    ocr.fullText.contains("Looking for", ignoreCase = true) ||
                    ocr.fullText.contains("Requesting", ignoreCase = true)) {
                    Log.i(TAG, "No 'For me' prompt, already on next screen")
                    return@AutomationStep StepResult.Skip("No 'For me' prompt")
                }

                // If we still see ride prices, the screen hasn't transitioned yet from
                // ride options. The "For me" on ride options is a label, NOT the booking prompt.
                // Don't tap it — retry until the screen changes.
                val hasPrice = ocr.fullText.contains("LKR", true) || ocr.fullText.contains("Rs", true)
                val hasChoose = ocr.fullText.contains("Choose", true)
                if (hasPrice || hasChoose) {
                    Log.i(TAG, "Still on ride options screen (hasPrice=$hasPrice, hasChoose=$hasChoose) — waiting for transition")
                    return@AutomationStep StepResult.Retry("Still on ride options screen")
                }

                // Now look for the actual "For me" prompt (appears after ride options transition)
                val forMeNode = NodeFinder.findByText(root, "For me")
                    ?: NodeFinder.findByText(root, "For Me")
                if (forMeNode != null) {
                    Log.i(TAG, "Found 'For me' prompt, tapping")
                    if (ActionExecutor.click(forMeNode)) {
                        return@AutomationStep StepResult.Success
                    }
                }

                val forMeBlocks = ScreenReader.findTextBlocks(ocr, "For me")
                if (forMeBlocks.isNotEmpty() && forMeBlocks.first().bounds != null) {
                    val b = forMeBlocks.first().bounds!!
                    Log.i(TAG, "Tapping 'For me' via OCR at (${b.centerX()}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                    return@AutomationStep StepResult.Success
                }
            }

            // Not shown — skip
            Log.i(TAG, "No 'For me' prompt detected, skipping")
            StepResult.Skip("No 'For me' prompt")
        }
    )

    /**
     * Tap "Confirm pickup" button after choosing ride type.
     */
    private fun tapConfirmPickup() = AutomationStep(
        name = "Tap Confirm Pickup",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 15_000,
        delayAfterMs = 2000,
        maxRetries = 5,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // Try accessibility first
            val confirmNode = NodeFinder.findByText(root, "Confirm pickup")
                ?: NodeFinder.findByText(root, "Confirm Pickup")
                ?: NodeFinder.findByText(root, "CONFIRM PICKUP")
                ?: NodeFinder.findByText(root, "Confirm")
            if (confirmNode != null) {
                Log.i(TAG, "Tapping 'Confirm pickup' via accessibility")
                if (ActionExecutor.click(confirmNode)) {
                    return@AutomationStep StepResult.Success
                }
            }

            // OCR fallback
            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                Log.i(TAG, "Confirm screen OCR: ${ocr.fullText.take(300)}")

                // Check if ride is already being requested (skip confirm)
                if (ocr.fullText.contains("Looking for", ignoreCase = true) ||
                    ocr.fullText.contains("Requesting", ignoreCase = true)) {
                    Log.i(TAG, "Ride already being requested, skipping confirm")
                    return@AutomationStep StepResult.Skip("Already requesting")
                }

                val blocks = ScreenReader.findTextBlocks(ocr, "Confirm")
                    .sortedByDescending { it.bounds?.top ?: 0 } // Bottom-most = button
                if (blocks.isNotEmpty() && blocks.first().bounds != null) {
                    val b = blocks.first().bounds!!
                    Log.i(TAG, "Tapping 'Confirm pickup' via OCR at (${b.centerX()}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                    return@AutomationStep StepResult.Success
                }
            }

            StepResult.Retry("Could not find 'Confirm pickup' button")
        }
    )

    /**
     * Handle Uber's "Confirm new fare" banner — shown after pickup
     * confirmation when the pickup point change caused the fare to update
     * ("Your total fare was updated to reflect your new pick up point").
     * Taps the "Confirm fare" button so the booking proceeds; skips if the
     * banner isn't present (it's optional — most bookings don't show it).
     */
    private fun handleConfirmNewFarePrompt() = AutomationStep(
        name = "Handle 'Confirm new fare' banner",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 8_000,
        delayAfterMs = 1500,
        maxRetries = 3,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // Already past the banner?
            val pastNode = NodeFinder.findByText(root, "Looking for")
                ?: NodeFinder.findByText(root, "Requesting")
                ?: NodeFinder.findByText(root, "Finding your ride")
                ?: NodeFinder.findByText(root, "Meet at")
                ?: NodeFinder.findByText(root, "Your driver")
            if (pastNode != null) return@AutomationStep StepResult.Skip("Past new-fare banner")

            // Accessibility first for the Confirm-fare button. These labels
            // are specific to this banner so a hit is safe.
            val confirmFareCandidates = listOf(
                "Confirm fare",
                "Confirm Fare",
                "Confirm new fare"
            )
            for (label in confirmFareCandidates) {
                val node = NodeFinder.findByText(root, label, exact = true)
                    ?: NodeFinder.findByText(root, label)
                if (node != null && ActionExecutor.click(node)) {
                    Log.i(TAG, "Tapped '$label' via accessibility (new-fare banner)")
                    return@AutomationStep StepResult.Success
                }
            }

            // OCR fallback — verify the banner text is on screen before
            // tapping a "Confirm" label; several other Uber screens have a
            // plain "Confirm" button (e.g. "Confirm pickup") we must not
            // mis-tap here.
            val ocr = ScreenReader.captureAndRead(service) ?: return@AutomationStep StepResult.Skip("No OCR")
            val text = ocr.fullText.lowercase()

            // Fare-expired takes precedence — let outer recovery handle it.
            if (text.contains("fare has expired") || text.contains("fare expired")) {
                return@AutomationStep StepResult.Skip("Fare expired — outer recovery handles")
            }

            val hasBanner = text.contains("confirm new fare") ||
                text.contains("total fare was updated") ||
                text.contains("fare was updated") ||
                (text.contains("new fare") && text.contains("pick up"))
            if (!hasBanner) {
                return@AutomationStep StepResult.Skip("New-fare banner not present")
            }
            Log.i(TAG, "Detected 'Confirm new fare' banner")
            for (label in confirmFareCandidates) {
                val blocks = ScreenReader.findTextBlocks(ocr, label)
                if (blocks.isNotEmpty() && blocks.first().bounds != null) {
                    val b = blocks.first().bounds!!
                    Log.i(TAG, "Tapping '$label' via OCR at (${b.centerX()}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                    return@AutomationStep StepResult.Success
                }
            }
            // Banner visible but tap target missing — retry.
            StepResult.Retry("Banner visible but Confirm-fare button not found")
        }
    )

    /**
     * Handle "Is this trip for someone else?" prompt that appears AFTER
     * confirming the pickup location when you are far from the pickup.
     * Tap "No, it's for me" if shown, otherwise skip.
     */
    private fun handleNotForSomeoneElsePrompt() = AutomationStep(
        name = "Handle 'someone else' prompt (if any)",
        waitCondition = { root ->
            root.packageName?.toString() == PACKAGE
        },
        timeoutMs = 12_000,
        delayAfterMs = 1000,
        maxRetries = 4,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // ==== Are we already past the popup? Then Skip. ====
            val pastPopupNode = NodeFinder.findByText(root, "Looking for")
                ?: NodeFinder.findByText(root, "Requesting")
                ?: NodeFinder.findByText(root, "Finding your ride")
                ?: NodeFinder.findByText(root, "Meet at")
                ?: NodeFinder.findByText(root, "Your driver")
            if (pastPopupNode != null) {
                return@AutomationStep StepResult.Skip("Past 'someone else' popup")
            }

            // ==== Try accessibility first for the button. ====
            val noForMeCandidates = listOf(
                "No, it's for me",
                "No, It's For Me",
                "No, it is for me",
                "it's for me",
                "For me",
                "No"
            )
            for (label in noForMeCandidates) {
                val node = NodeFinder.findByText(root, label, exact = true)
                    ?: NodeFinder.findByText(root, label)
                if (node != null && ActionExecutor.click(node)) {
                    Log.i(TAG, "Tapped '$label' via accessibility")
                    return@AutomationStep StepResult.Success
                }
            }

            // ==== OCR pass to double-check "past popup" markers AND find button. ====
            val ocr = ScreenReader.captureAndRead(service)
            if (ocr != null) {
                val text = ocr.fullText.lowercase()
                val pastPopupText = text.contains("looking for") ||
                    text.contains("requesting") ||
                    text.contains("finding your ride") ||
                    text.contains("meet at") ||
                    text.contains("pick-up spot") ||
                    text.contains("your driver")
                if (pastPopupText) {
                    return@AutomationStep StepResult.Skip("Past 'someone else' popup")
                }

                // Fare-expired shows here sometimes too — let outer recovery handle.
                if (text.contains("fare has expired") || text.contains("fare expired")) {
                    return@AutomationStep StepResult.Skip("Fare expired — outer recovery handles")
                }

                val hasPopupText = text.contains("someone else") ||
                    text.contains("for someone else") ||
                    text.contains("it's for me")
                if (hasPopupText) {
                    for (label in listOf("No, it's for me", "it's for me", "For me", "No")) {
                        val blocks = ScreenReader.findTextBlocks(ocr, label)
                        if (blocks.isNotEmpty() && blocks.first().bounds != null) {
                            val b = blocks.first().bounds!!
                            Log.i(TAG, "Tapping '$label' via OCR at (${b.centerX()}, ${b.centerY()})")
                            ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                            return@AutomationStep StepResult.Success
                        }
                    }
                }
            }

            // Neither past-popup markers nor the popup itself detected. OCR
            // may have missed the text or the popup hasn't rendered yet.
            // Retry rather than silently Skip.
            Log.w(TAG, "'Someone else' popup state unclear — retrying")
            StepResult.Retry("'Someone else' popup state unclear")
        }
    )

    /**
     * Handle the "Continue without seeing fare?" dialog that Uber shows when
     * booking a route where the fare isn't displayed on ride options.
     * Taps "Continue"; skips if the dialog isn't present.
     */
    private fun handleContinueWithoutFarePrompt() = AutomationStep(
        name = "Handle 'Continue without seeing fare' dialog",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 12_000,
        delayAfterMs = 1500,
        maxRetries = 4,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // ==== Are we already past the popup? Check accessibility first
            // for reliable markers before doing anything else. ====
            val pastDialogNode = NodeFinder.findByText(root, "Meet at")
                ?: NodeFinder.findByText(root, "Looking for")
                ?: NodeFinder.findByText(root, "Requesting")
                ?: NodeFinder.findByText(root, "Finding your ride")
                ?: NodeFinder.findByText(root, "Your driver")
            if (pastDialogNode != null) {
                return@AutomationStep StepResult.Skip("Past fare dialog")
            }

            // ==== Continue button visible via accessibility? Tap it.
            // This is the reliable path — OCR-based detection was skipping
            // silently when the dialog text was ambiguous. Since a lone
            // "Continue" button on the confirm-pickup screen is specific to
            // this popup, tapping it directly is safe. ====
            val continueCandidates = listOf(
                "Continue",
                "CONTINUE",
                "Continue anyway",
                "Yes, continue"
            )
            for (label in continueCandidates) {
                val node = NodeFinder.findByText(root, label, exact = true)
                    ?: NodeFinder.findByText(root, label)
                if (node != null) {
                    Log.i(TAG, "Tapping '$label' via accessibility (Continue-without-fare)")
                    if (ActionExecutor.click(node)) return@AutomationStep StepResult.Success
                }
            }

            // ==== OCR pass — dual purpose: verify past-dialog markers AND
            // find a Continue button if accessibility missed it. ====
            val ocr = ScreenReader.captureAndRead(service)
                ?: return@AutomationStep StepResult.Retry("No screen capture")
            val text = ocr.fullText.lowercase()

            val pastDialogText = text.contains("meet at") ||
                text.contains("pick-up spot") ||
                text.contains("confirming") ||
                text.contains("requesting") ||
                text.contains("looking for") ||
                text.contains("finding your ride") ||
                text.contains("your driver")
            if (pastDialogText) {
                return@AutomationStep StepResult.Skip("Past fare dialog")
            }

            // Fare-expired popup arriving before Continue — let outer
            // submitBookingWithFareRecovery handle it on its next boundary.
            if (text.contains("fare has expired") || text.contains("fare expired")) {
                return@AutomationStep StepResult.Skip("Fare expired — outer recovery handles")
            }

            // OCR-based tap.
            for (label in continueCandidates) {
                val blocks = ScreenReader.findTextBlocks(ocr, label)
                if (blocks.isNotEmpty() && blocks.first().bounds != null) {
                    val b = blocks.first().bounds!!
                    Log.i(TAG, "Tapping '$label' via OCR at (${b.centerX()}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                    return@AutomationStep StepResult.Success
                }
            }

            // Nothing conclusive. Retry rather than silently Skip — silent
            // Skip is what caused the "script didn't tap Continue" bug.
            Log.w(TAG, "Fare dialog state unclear — retrying")
            StepResult.Retry("Fare dialog state unclear")
        }
    )

    // ==========================================================================================
    // FALLBACK PRICE-READ FLOW — when the ride options screen hides the fare, enter the
    // booking flow just far enough to reveal the price on the "Confirming ride" screen,
    // then cancel the request. Gated by collectedData["uber_price_fallback_needed"].
    // ==========================================================================================

    /**
     * Uber sometimes opens the ride-options bottom sheet half-collapsed, hiding
     * everything below the first option (Moto). Drag up from the sheet handle
     * area to reveal Tuk/Car/Zip/Zip Intercity rows and their fares.
     * Prefers anchoring the swipe at "Gathering options" text, else a visible
     * vehicle label, else 75% of screen height.
     */
    private suspend fun expandRideOptionsSheet(service: AutomataAccessibilityService): Boolean {
        val (screenW, screenH) = ActionExecutor.getScreenSize(service)
        val centerX = screenW / 2f

        var startY = screenH * 0.75f
        var anchor = "screen 75%"
        val ocr = ScreenReader.captureAndRead(service)
        if (ocr != null) {
            val anchors = listOf("Gathering options", "Moto", "Tuk", "Car", "Zip")
            for (text in anchors) {
                val b = ScreenReader.findTextBlocks(ocr, text).firstOrNull()?.bounds
                if (b != null) {
                    startY = b.centerY().toFloat()
                    anchor = text
                    break
                }
            }
        }

        val endY = screenH * 0.20f
        Log.i(TAG, "Expanding ride options sheet: swipe from ($centerX,$startY anchor=$anchor) to ($centerX,$endY)")
        val ok = ActionExecutor.swipe(service, centerX, startY, centerX, endY, durationMs = 500)
        kotlinx.coroutines.delay(1000)
        return ok
    }

    /**
     * Tap a button by text, trying accessibility first then OCR.
     * Returns true if a tap was dispatched (does not verify outcome).
     */
    private suspend fun tryTapByText(
        service: AutomataAccessibilityService,
        root: android.view.accessibility.AccessibilityNodeInfo,
        primaryText: String,
        alternates: List<String> = emptyList()
    ): Boolean {
        val candidates = listOf(primaryText) + alternates
        for (text in candidates) {
            val node = NodeFinder.findByText(root, text, exact = true)
                ?: NodeFinder.findByText(root, text)
            if (node != null) {
                Log.i(TAG, "Tapping '$text' via accessibility")
                if (ActionExecutor.click(node)) return true
            }
        }
        val ocr = ScreenReader.captureAndRead(service) ?: return false
        for (text in candidates) {
            val blocks = ScreenReader.findTextBlocks(ocr, text)
            if (blocks.isNotEmpty() && blocks.first().bounds != null) {
                val b = blocks.first().bounds!!
                Log.i(TAG, "Tapping '$text' via OCR at (${b.centerX()}, ${b.centerY()})")
                ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                return true
            }
        }
        return false
    }

    /**
     * True if Uber's "This fare has expired. Please request again." popup is
     * currently visible. Used by both the race-mode booking recovery
     * ([submitBookingWithFareRecovery]) and the cheapest-mode price-read
     * fallback ([fallbackEnterBookingAndCapturePrice]).
     */
    private suspend fun isFareExpired(service: AutomataAccessibilityService): Boolean {
        val ocr = ScreenReader.captureAndRead(service) ?: return false
        val text = ocr.fullText.lowercase()
        return text.contains("fare has expired") ||
            text.contains("fare expired") ||
            (text.contains("something went wrong") && text.contains("request again"))
    }

    /** Tap OK on the fare-expired popup and wait for the ride-options screen to settle. */
    private suspend fun dismissFareExpired(service: AutomataAccessibilityService) {
        val r = service.getRootNode() ?: return
        Log.w(TAG, "[fallback] Dismissing fare-expired popup")
        tryTapByText(service, r, "Ok", listOf("OK", "Okay"))
        kotlinx.coroutines.delay(2500)
    }

    /**
     * Run one sub-step with its own timeout/retry budget, checking for the
     * fare-expired popup on every retry cycle. Returns a small sentinel string:
     *   "success"           — step completed (Success/SuccessWithData/Skip)
     *   "fare_expired"      — Uber's fare-expired popup appeared
     *   "failure:<reason>"  — step failed or timed out (reason after the colon)
     *
     * Shared by [submitBookingWithFareRecovery] and [fallbackEnterBookingAndCapturePrice].
     */
    private suspend fun runSubStep(
        service: AutomataAccessibilityService,
        step: AutomationStep,
        ctx: StepContext
    ): String {
        val deadline = System.currentTimeMillis() + step.timeoutMs
        var attempts = 0
        while (System.currentTimeMillis() < deadline && attempts <= step.maxRetries) {
            if (isFareExpired(service)) return "fare_expired"
            val r = service.getRootNode()
            if (r == null) {
                kotlinx.coroutines.delay(300)
                continue
            }
            if (!step.waitCondition(r)) {
                kotlinx.coroutines.delay(400)
                continue
            }
            when (val result = step.action(r, ctx)) {
                is StepResult.Success,
                is StepResult.SuccessWithData,
                is StepResult.Skip -> {
                    kotlinx.coroutines.delay(step.delayAfterMs)
                    return "success"
                }
                is StepResult.Retry -> {
                    if (isFareExpired(service)) return "fare_expired"
                    attempts++
                    kotlinx.coroutines.delay(600)
                }
                is StepResult.Failure -> return "failure:${result.reason}"
            }
        }
        return if (isFareExpired(service)) "fare_expired" else "failure:Timed out in '${step.name}'"
    }

    /**
     * Race-mode booking submission with fare-expired popup recovery.
     *
     * Runs [tapConfirmPickup] → [handleContinueWithoutFarePrompt] → optionally
     * [handleNotForSomeoneElsePrompt] as an inline sub-sequence, checking for
     * Uber's "This fare has expired" popup at every sub-step boundary. On
     * detection the popup is dismissed, then the vehicle is re-selected
     * ([selectRideType] + [tapChooseRide]) to refresh the fare, and the submit
     * sub-sequence retries — up to 3 attempts total. Returns
     * `Failure("UBER_FARE_EXPIRED")` on give-up, which the existing race soft-fail
     * wrapper ([RideOrchestrator.RACE_UBER_BOOKING_FAILED_KEY]) already handles.
     *
     * Intercity (Zip) is not supported — the recovery head would need to re-run
     * `handleIntercityTripPrompt` / `handleDepartureTimePrompt` /
     * `tapBookIntercityTrip` as well, which is deferred to a follow-up.
     */
    private fun submitBookingWithFareRecovery(
        uberRideType: String,
        autoBypassSomeoneElse: Boolean
    ) = AutomationStep(
        name = "Submit Uber booking",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 60_000,
        delayAfterMs = 500,
        maxRetries = 0,
        action = { _, ctx ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            val submitSubSteps = buildList {
                add(tapConfirmPickup())
                // Uber may show a "Confirm new fare" banner right after the
                // pickup tap when the location change causes a fare update.
                // Placed before the Continue-without-fare handler so the
                // new-fare popup gets first look at the screen; the two
                // popups are usually mutually exclusive.
                add(handleConfirmNewFarePrompt())
                add(handleContinueWithoutFarePrompt())
                if (autoBypassSomeoneElse) add(handleNotForSomeoneElsePrompt())
            }
            val recoveryHead = listOf(
                selectRideType(uberRideType),
                tapChooseRide(uberRideType)
            )

            // Cap at 2 attempts — after seeing fare-expired twice, giving up
            // is faster and less annoying than a third round-trip. Race mode
            // will soft-fail Uber, PickMe (or the race timeout) takes over.
            val maxAttempts = 2
            for (attempt in 1..maxAttempts) {
                Log.i(TAG, "[submit] Attempt $attempt/$maxAttempts")
                var fareExpiredHit = false
                for (subStep in submitSubSteps) {
                    when (val result = runSubStep(service, subStep, ctx)) {
                        "success" -> { /* continue */ }
                        "fare_expired" -> {
                            Log.w(TAG, "[submit] Fare-expired popup during '${subStep.name}' (attempt $attempt)")
                            dismissFareExpired(service)
                            fareExpiredHit = true
                            break
                        }
                        else -> {
                            val reason = result.removePrefix("failure:")
                            Log.w(TAG, "[submit] Sub-step '${subStep.name}' failed: $reason")
                            return@AutomationStep StepResult.Failure(reason)
                        }
                    }
                }
                if (!fareExpiredHit) return@AutomationStep StepResult.Success

                // Fare expired — re-select vehicle before next submit attempt.
                for (recoveryStep in recoveryHead) {
                    when (val r = runSubStep(service, recoveryStep, ctx)) {
                        "success" -> { /* continue */ }
                        "fare_expired" -> {
                            // Popup came back during recovery — dismiss and let the
                            // outer loop try again from scratch on the next attempt.
                            dismissFareExpired(service)
                        }
                        else -> {
                            val reason = r.removePrefix("failure:")
                            Log.w(TAG, "[submit] Recovery step '${recoveryStep.name}' failed: $reason")
                            return@AutomationStep StepResult.Failure(
                                "Fare-expired recovery failed at '${recoveryStep.name}': $reason"
                            )
                        }
                    }
                }
            }

            Log.e(TAG, "[submit] Fare expired $maxAttempts times — giving up")
            StepResult.Failure("UBER_FARE_EXPIRED")
        }
    )

    /**
     * Wait for the "Confirming ride" / "Meet at your pick-up spot" screen to appear.
     * Sets the safety sentinel collectedData["uber_fallback_in_progress"] so downstream
     * logic knows a real Uber request is live and must be cancelled.
     */
    private fun fallbackWaitForConfirmingScreen() = AutomationStep(
        name = "Wait for Uber confirming screen",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 12_000,
        delayAfterMs = 1000,
        maxRetries = 3,
        action = { _, ctx ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            val ocr = ScreenReader.captureAndRead(service)
                ?: return@AutomationStep StepResult.Retry("No screen capture")

            val text = ocr.fullText.lowercase()
            val onConfirming = text.contains("meet at") ||
                text.contains("pick-up spot") ||
                text.contains("confirming") ||
                text.contains("requesting")

            if (onConfirming) {
                ctx.collectedData["uber_fallback_in_progress"] = "true"
                Log.w(TAG, "[fallback] On Uber confirming screen — booking live, will extract price and cancel")
                return@AutomationStep StepResult.Success
            }
            SecureLog.verbose(TAG, "[fallback] Not yet on confirming screen: ${ocr.fullText.take(200)}")
            StepResult.Retry("Not yet on confirming screen")
        }
    )

    /**
     * Tap the three-horizontal-dots icon next to "Meet at your pick-up spot" to expand
     * trip details and reveal the fare. Three-tier strategy:
     * 1. accessibility content-description (More/Trip details/Expand)
     * 2. rightmost clickable node on the same row as "Meet at"
     * 3. coordinate taps at x=92%/88%/95% of screen width
     * Verifies success by detecting a price in re-OCR.
     */
    private fun fallbackExpandTripDetails() = AutomationStep(
        name = "Expand Uber trip details (tap three-dots)",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 10_000,
        delayAfterMs = 1500,
        maxRetries = 3,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            val pricePattern = Regex("""(?:LKR|[Rr]s\.?)\s*(\d[\d,.]*)""", RegexOption.IGNORE_CASE)

            suspend fun verifyPriceRevealed(): Boolean {
                kotlinx.coroutines.delay(800)
                val after = ScreenReader.captureAndRead(service) ?: return false
                return after.blocks.any { pricePattern.containsMatchIn(it.text) }
            }

            // If a price is already visible, we're done
            ScreenReader.captureAndRead(service)?.let { ocr ->
                if (ocr.blocks.any { pricePattern.containsMatchIn(it.text) }) {
                    Log.i(TAG, "[fallback] Price already visible, no expand needed")
                    return@AutomationStep StepResult.Success
                }
            }

            // Tier 1 — content description. Widened to cover Uber's various
            // labels for the three-dots overflow icon.
            val descCandidates = listOf(
                "More options",
                "More Options",
                "Trip details",
                "Trip Details",
                "Expand",
                "More",
                "Options",
                "Overflow menu",
                "Menu"
            )
            for (desc in descCandidates) {
                val node = NodeFinder.findByContentDescription(root, desc)
                if (node != null) {
                    Log.i(TAG, "[fallback] Tap trip-details via content-desc='$desc'")
                    if (ActionExecutor.click(node) || ActionExecutor.tapNodeCenter(service, node)) {
                        if (verifyPriceRevealed()) return@AutomationStep StepResult.Success
                    }
                }
            }

            // Need "Meet at" anchor for tiers 2 and 3. Note: swiping the sheet
            // up (previously attempted here) does NOT reveal the three-dots
            // on this screen — that gesture is for the ride-options screen,
            // not the confirming-ride screen. Just retry via the step's own
            // retry budget so a slower render gets a chance to complete.
            val ocr2 = ScreenReader.captureAndRead(service)
                ?: return@AutomationStep StepResult.Retry("No screen capture")
            val meetBlock = ScreenReader.findTextBlocks(ocr2, "Meet at").firstOrNull()
                ?: ScreenReader.findTextBlocks(ocr2, "pick-up").firstOrNull()
                ?: ScreenReader.findTextBlocks(ocr2, "Pick-up").firstOrNull()
                ?: ScreenReader.findTextBlocks(ocr2, "Pickup").firstOrNull()
            if (meetBlock?.bounds == null) {
                Log.w(TAG, "[fallback] Could not find 'Meet at' anchor — retrying")
                return@AutomationStep StepResult.Retry("'Meet at' row not visible")
            }
            val meetY = meetBlock.bounds!!.centerY()
            val (screenW, _) = ActionExecutor.getScreenSize(service)

            // Tier 2 — rightmost clickable node near the "Meet at" Y
            val rect = android.graphics.Rect()
            val candidates = NodeFinder.findAllNodesRecursive(root) { n ->
                if (!n.isClickable) return@findAllNodesRecursive false
                n.getBoundsInScreen(rect)
                if (rect.isEmpty) return@findAllNodesRecursive false
                kotlin.math.abs(rect.centerY() - meetY) < 80 && rect.right > screenW * 0.75f
            }
            val rightmost = candidates.maxByOrNull { n ->
                val r = android.graphics.Rect().also { n.getBoundsInScreen(it) }
                r.right
            }
            if (rightmost != null) {
                Log.i(TAG, "[fallback] Tap rightmost clickable near 'Meet at' row")
                if (ActionExecutor.click(rightmost) || ActionExecutor.tapNodeCenter(service, rightmost)) {
                    if (verifyPriceRevealed()) return@AutomationStep StepResult.Success
                }
            }

            // Tier 3 — coordinate fallback
            for (xRatio in listOf(0.92f, 0.88f, 0.95f)) {
                Log.i(TAG, "[fallback] Coordinate tap for 3-dots at xRatio=$xRatio, y=$meetY")
                ActionExecutor.tapAtCoordinates(service, screenW * xRatio, meetY.toFloat())
                if (verifyPriceRevealed()) return@AutomationStep StepResult.Success
            }

            StepResult.Retry("Could not expand trip details")
        }
    )

    /**
     * OCR the confirming screen up to 4 times and extract the fare. If still no price,
     * mark it unreadable but return Success — cancellation stages below MUST still run.
     */
    private fun fallbackExtractPrice(uberRideType: String) = AutomationStep(
        name = "Extract Uber price from booking screen",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 10_000,
        delayAfterMs = 500,
        maxRetries = 1,
        action = { _, ctx ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            val pricePattern = Regex("""(?:LKR|[Rr]s\.?)\s*(\d[\d,.]*)""", RegexOption.IGNORE_CASE)

            for (attempt in 1..4) {
                val ocr = ScreenReader.captureAndRead(service)
                if (ocr != null) {
                    SecureLog.verbose(TAG, "[fallback] extract pass $attempt: ${ocr.fullText.take(400)}")
                    for (block in ocr.blocks) {
                        val text = block.text
                        val match = pricePattern.find(text) ?: run {
                            val cleaned = text.replace(Regex("(?<=\\d)[lI](?=\\d)")) { "1" }
                                .replace(Regex("(?<=\\d)O(?=\\d)")) { "0" }
                            pricePattern.find(cleaned)
                        }
                        if (match != null) {
                            val raw = ScreenReader.sanitizePrice(match.groupValues[1])
                            val price = normalizePrice(raw)
                            ctx.collectedData["uber_price"] = price
                            ctx.collectedData["uber_price_via_booking"] = "true"
                            SecureLog.i(TAG, "[fallback] Captured Uber price for $uberRideType: LKR $price")
                            return@AutomationStep StepResult.Success
                        }
                    }
                }
                kotlinx.coroutines.delay(1500)
            }

            Log.w(TAG, "[fallback] Price still not visible after 4 OCR passes — marking unreadable, will cancel")
            ctx.collectedData["uber_fallback_price_unreadable"] = "true"
            StepResult.Success
        }
    )

    private fun fallbackTapUnconfirmTrip() = AutomationStep(
        name = "Tap 'Unconfirm trip'",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 8_000,
        delayAfterMs = 1500,
        maxRetries = 3,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")
            if (tryTapByText(service, root, "Unconfirm trip", listOf("Unconfirm", "Cancel trip"))) {
                StepResult.Success
            } else {
                StepResult.Retry("Could not find 'Unconfirm trip' button")
            }
        }
    )

    private fun fallbackTapSkip() = AutomationStep(
        name = "Tap 'Skip' on cancellation reason",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 12_000,
        delayAfterMs = 1500,
        maxRetries = 5,
        action = { root, ctx ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // Fast path: if we're already on the final cancel confirmation
            // screen (Yes, cancel / Cancel request), the reason screen was
            // skipped by Uber — pass through.
            val alreadyPast = NodeFinder.findByText(root, "Yes, cancel")
                ?: NodeFinder.findByText(root, "Cancel request")
                ?: NodeFinder.findByText(root, "Cancel Request")
            if (alreadyPast != null) {
                return@AutomationStep StepResult.Skip("Past reason screen")
            }

            // Accessibility + OCR search across Uber's Skip-label variants.
            val skipCandidates = listOf("Skip", "SKIP", "Skip for now", "Not now", "No thanks")
            for (label in skipCandidates) {
                if (tryTapByText(service, root, label)) {
                    Log.i(TAG, "[fallback] Tapped '$label' on cancel-reason screen")
                    return@AutomationStep StepResult.Success
                }
            }

            // Reason screen isn't up yet (may still be rendering) — retry
            // several times before giving up. Previously we Skipped silently,
            // which caused the entire cancel chain to fail when Uber was
            // slow to render the reason screen.
            val attempt = (ctx.collectedData["uber_skip_attempts"]?.toIntOrNull() ?: 0) + 1
            ctx.collectedData["uber_skip_attempts"] = attempt.toString()
            if (attempt >= 5) {
                // After 5 attempts, assume Uber's reason screen isn't coming
                // (some variants skip it entirely). Move on so fallbackTapFinalCancel
                // gets a chance instead of holding up the whole cancel chain.
                Log.i(TAG, "[fallback] No Skip button after $attempt attempts — assuming reason screen was skipped")
                return@AutomationStep StepResult.Skip("Reason screen never appeared")
            }
            Log.w(TAG, "[fallback] Skip button not found (attempt $attempt) — retrying")
            StepResult.Retry("Skip button not visible yet")
        }
    )

    private fun fallbackTapCancelRequest() = AutomationStep(
        name = "Tap 'Cancel request'",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 10_000,
        delayAfterMs = 2000,
        maxRetries = 5,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")
            if (tryTapByText(service, root, "Cancel request", listOf("Cancel Request", "CANCEL REQUEST"))) {
                StepResult.Success
            } else {
                StepResult.Retry("Could not find 'Cancel request' button")
            }
        }
    )

    /**
     * Tap the final cancel confirmation button on Uber's cancel flow.
     * Pre-accept shows "Cancel request"; post-accept shows "Yes, cancel".
     * Both endpoints look the same up to this point, so we probe both in one step.
     */
    private fun fallbackTapFinalCancel() = AutomationStep(
        name = "Tap final cancel button",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 10_000,
        delayAfterMs = 2000,
        maxRetries = 5,
        action = { root, _ ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")
            if (tryTapByText(
                    service,
                    root,
                    "Yes, cancel",
                    listOf("YES, CANCEL", "Cancel request", "Cancel Request", "CANCEL REQUEST")
                )
            ) {
                StepResult.Success
            } else {
                StepResult.Retry("Could not find final cancel button")
            }
        }
    )

    /**
     * Cancel a live Uber request. Pre-accept and post-accept flows share the first
     * three taps (3-dots → Unconfirm trip → Skip) and differ only on the final button
     * ("Cancel request" vs "Yes, cancel"). fallbackTapFinalCancel probes both.
     * Ends with verify + force-close safety net that emits RACE_CANCEL_FAILED_UBER.
     */
    fun buildCancelSteps(context: Context): List<AutomationStep> = listOf(
        raceBringToForeground(context),
        raceMarkUberInProgress(),
        fallbackExpandTripDetails(),
        fallbackTapUnconfirmTrip(),
        fallbackTapSkip(),
        fallbackTapFinalCancel(),
        raceVerifyUberCancelled(context)
    )

    private fun raceBringToForeground(context: Context) = AutomationStep(
        name = "Bring Uber to foreground",
        waitCondition = { true },
        timeoutMs = 5_000,
        delayAfterMs = 1500,
        action = { _, _ ->
            if (AutomationEngine.bringToForeground(context, PACKAGE)) {
                StepResult.Success
            } else {
                if (AutomationEngine.launchApp(context, PACKAGE)) StepResult.Success
                else StepResult.Failure("Could not bring Uber to foreground")
            }
        }
    )

    /** Tell fallbackVerifyCancelledAndFinalize that an Uber request is live so it runs. */
    private fun raceMarkUberInProgress() = AutomationStep(
        name = "Mark Uber request live",
        waitCondition = { true },
        timeoutMs = 1_000,
        action = { _, ctx ->
            ctx.collectedData["uber_fallback_in_progress"] = "true"
            // Clear any stale price-unreadable flag from a prior price-read fallback;
            // we don't want the verify step to emit UBER_FALLBACK_PRICE_UNREADABLE here.
            ctx.collectedData.remove("uber_fallback_price_unreadable")
            StepResult.Success
        }
    )

    /**
     * Race-mode variant of fallbackVerifyCancelledAndFinalize that emits
     * RACE_CANCEL_FAILED_UBER instead of UBER_FALLBACK_CANCEL_FAILED on failure.
     */
    private fun raceVerifyUberCancelled(context: Context) = AutomationStep(
        name = "Verify Uber ride cancelled",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 10_000,
        delayAfterMs = 1000,
        maxRetries = 1,
        action = { _, ctx ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            suspend fun onRideInProgress(): Boolean {
                val ocr = ScreenReader.captureAndRead(service) ?: return true
                val text = ocr.fullText.lowercase()
                return text.contains("looking for") ||
                    text.contains("finding your ride") ||
                    text.contains("driver is on") ||
                    text.contains("arriving in") ||
                    text.contains("pick up in") ||
                    text.contains("meet at") ||
                    text.contains("confirming")
            }

            if (!onRideInProgress()) {
                ctx.collectedData.remove("uber_fallback_in_progress")
                Log.i(TAG, "[race-cancel] Uber cancelled cleanly")
                return@AutomationStep StepResult.Success
            }
            Log.w(TAG, "[race-cancel] Still on ride-in-progress — emergency back gestures")
            repeat(3) {
                ActionExecutor.pressBack(service)
                kotlinx.coroutines.delay(500)
            }
            if (!onRideInProgress()) {
                ctx.collectedData.remove("uber_fallback_in_progress")
                Log.w(TAG, "[race-cancel] Cancelled via back gestures")
                return@AutomationStep StepResult.Success
            }
            Log.e(TAG, "[race-cancel] Back gestures failed — force-closing Uber")
            AutomationEngine.forceCloseApp(context, PACKAGE)
            kotlinx.coroutines.delay(2000)
            StepResult.Failure("RACE_CANCEL_FAILED_UBER")
        }
    )

    /**
     * Terminal safety net. If we're still on a ride-in-progress screen:
     * (1) try global back gestures, then (2) force-close Uber as a last resort.
     * Returns Failure("UBER_FALLBACK_CANCEL_FAILED") if cancellation can't be confirmed —
     * the user must check the Uber app manually.
     */
    private fun fallbackVerifyCancelledAndFinalize(context: Context) = AutomationStep(
        name = "Verify Uber ride cancelled",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 10_000,
        delayAfterMs = 1000,
        maxRetries = 1,
        action = { _, ctx ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            if (ctx.collectedData["uber_fallback_in_progress"] != "true") {
                return@AutomationStep StepResult.Success
            }

            suspend fun onRideInProgress(): Boolean {
                val ocr = ScreenReader.captureAndRead(service) ?: return true
                val text = ocr.fullText.lowercase()
                return text.contains("looking for") ||
                    text.contains("finding your ride") ||
                    text.contains("driver is on") ||
                    text.contains("arriving in") ||
                    text.contains("meet at") ||
                    text.contains("confirming")
            }

            if (!onRideInProgress()) {
                ctx.collectedData.remove("uber_fallback_in_progress")
                if (ctx.collectedData["uber_fallback_price_unreadable"] == "true") {
                    Log.w(TAG, "[fallback] Cancelled cleanly but price was unreadable")
                    return@AutomationStep StepResult.Failure("UBER_FALLBACK_PRICE_UNREADABLE")
                }
                Log.i(TAG, "[fallback] Uber request cancelled cleanly")
                return@AutomationStep StepResult.Success
            }

            Log.w(TAG, "[fallback] Still on ride-in-progress screen — emergency back gestures")
            repeat(3) {
                ActionExecutor.pressBack(service)
                kotlinx.coroutines.delay(500)
            }

            if (!onRideInProgress()) {
                ctx.collectedData.remove("uber_fallback_in_progress")
                Log.w(TAG, "[fallback] Cancelled via back gestures")
                if (ctx.collectedData["uber_fallback_price_unreadable"] == "true") {
                    return@AutomationStep StepResult.Failure("UBER_FALLBACK_PRICE_UNREADABLE")
                }
                return@AutomationStep StepResult.Success
            }

            Log.e(TAG, "[fallback] Back gestures failed — force-closing Uber")
            AutomationEngine.forceCloseApp(context, PACKAGE)
            kotlinx.coroutines.delay(2000)
            StepResult.Failure("UBER_FALLBACK_CANCEL_FAILED")
        }
    )

    /**
     * Walk through the booking flow (Choose → Confirm pickup → Confirming screen →
     * expand details → read price) with an internal 3-attempt retry loop that handles
     * Uber's "fare has expired" popup. Each sub-step runs with its own timeout and
     * retries; between passes we OCR-detect the popup and, if present, tap "Ok" to
     * return to ride options and restart the flow.
     *
     * Returns Failure("UBER_FARE_EXPIRED") if the popup keeps appearing on 3 attempts.
     */
    private fun fallbackEnterBookingAndCapturePrice(uberRideType: String) = AutomationStep(
        name = "Enter Uber booking and capture price",
        waitCondition = { root -> root.packageName?.toString() == PACKAGE },
        timeoutMs = 180_000,
        delayAfterMs = 500,
        maxRetries = 0,
        action = { _, ctx ->
            val service = AutomataAccessibilityService.instance.value
                ?: return@AutomationStep StepResult.Failure("No accessibility service")

            // Note: selectRideType is prepended to close a latent bug — Uber
            // sometimes deselects the vehicle after tapping OK on the
            // fare-expired popup, and without re-selecting, tapChooseRide
            // can't find "Choose <ride>" and retry-exhausts.
            val subSteps = listOf(
                selectRideType(uberRideType),
                tapChooseRide(uberRideType),
                tapConfirmPickup(),
                handleConfirmNewFarePrompt(),
                handleContinueWithoutFarePrompt(),
                handleNotForSomeoneElsePrompt(),
                fallbackWaitForConfirmingScreen(),
                fallbackExpandTripDetails(),
                fallbackExtractPrice(uberRideType)
            )

            // Cap at 2 attempts — after two fare-expired popups in a row Uber
            // is unlikely to give us a valid fare; failing fast keeps the
            // whole race from stalling on this one app.
            val maxAttempts = 2
            for (attempt in 1..maxAttempts) {
                Log.i(TAG, "[fallback] Booking-flow attempt $attempt/$maxAttempts")
                var fareExpiredHit = false

                for (subStep in subSteps) {
                    when (val result = runSubStep(service, subStep, ctx)) {
                        "success" -> {
                            // continue to next sub-step
                        }
                        "fare_expired" -> {
                            Log.w(TAG, "[fallback] Fare-expired popup during '${subStep.name}' (attempt $attempt)")
                            dismissFareExpired(service)
                            // If we had marked the request as live, we're no longer on the
                            // confirming screen — clear so downstream cancellation is a no-op
                            ctx.collectedData.remove("uber_fallback_in_progress")
                            fareExpiredHit = true
                            break
                        }
                        else -> {
                            val reason = result.removePrefix("failure:")
                            Log.w(TAG, "[fallback] Sub-step '${subStep.name}' failed: $reason")
                            return@AutomationStep StepResult.Failure(reason)
                        }
                    }
                }

                if (!fareExpiredHit) return@AutomationStep StepResult.Success
            }

            Log.e(TAG, "[fallback] Fare expired $maxAttempts times — giving up")
            StepResult.Failure("UBER_FARE_EXPIRED")
        }
    )

    /**
     * Builds the gated fallback chain. The first step (gate) checks
     * collectedData["uber_price_fallback_needed"] and flips a shared @Volatile flag;
     * subsequent steps short-circuit their waitCondition and action when the flag is set
     * to "skip" — mirrors buildConditionalBookingSteps in RideOrchestrator.
     */
    private fun buildFallbackPriceReadSteps(
        uberRideType: String,
        context: Context
    ): List<AutomationStep> {
        val skipFallback = object { @Volatile var value = true }

        val gateStep = AutomationStep(
            name = "[Uber fallback] Check if fallback needed",
            waitCondition = { true },
            timeoutMs = 1_000,
            delayAfterMs = 0,
            action = { _, ctx ->
                val needed = ctx.collectedData["uber_price_fallback_needed"] == uberRideType
                skipFallback.value = !needed
                if (needed) {
                    Log.w(TAG, "[fallback] Price missing for $uberRideType — entering Uber booking flow to extract price")
                    StepResult.Success
                } else {
                    StepResult.Skip("Price captured normally, fallback not needed")
                }
            }
        )

        val innerSteps = listOf(
            fallbackEnterBookingAndCapturePrice(uberRideType),
            fallbackTapUnconfirmTrip(),
            fallbackTapSkip(),
            fallbackTapCancelRequest(),
            fallbackVerifyCancelledAndFinalize(context)
        )

        val gated = innerSteps.map { step ->
            AutomationStep(
                name = "[Uber fallback] ${step.name}",
                waitCondition = { root -> if (skipFallback.value) true else step.waitCondition(root) },
                timeoutMs = step.timeoutMs,
                maxRetries = step.maxRetries,
                delayAfterMs = step.delayAfterMs,
                delayBeforeMs = step.delayBeforeMs,
                action = { root, ctx ->
                    if (skipFallback.value) StepResult.Skip("Fallback not needed")
                    else step.action(root, ctx)
                }
            )
        }

        return listOf(gateStep) + gated
    }
}
