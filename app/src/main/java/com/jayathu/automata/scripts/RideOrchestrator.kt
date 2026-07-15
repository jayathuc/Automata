package com.jayathu.automata.scripts

import android.content.Context
import android.util.Log
import com.jayathu.automata.data.model.DecisionMode
import com.jayathu.automata.data.model.RideApp
import com.jayathu.automata.data.model.TaskConfig
import com.jayathu.automata.engine.ActionExecutor
import com.jayathu.automata.engine.AutomationEngine
import com.jayathu.automata.engine.AutomationStep
import com.jayathu.automata.engine.NodeFinder
import com.jayathu.automata.engine.ScreenReader
import com.jayathu.automata.engine.StepResult
import com.jayathu.automata.notification.RideNotificationListener
import com.jayathu.automata.service.AutomataAccessibilityService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay

data class OrchestratorResult(
    val pickMePrice: Double? = null,
    val uberPrice: Double? = null,
    val pickMeEta: Int? = null,
    val uberEta: Int? = null,
    val winner: RideApp? = null,
    val error: String? = null
)

class RideOrchestrator(
    private val context: Context,
    private val autoBypassSomeoneElse: Boolean = true,
    private val autoCloseApps: Boolean = false,
    private val preferredApp: RideApp = RideApp.PICKME,
    private val onComparisonReady: ((Map<String, String>) -> Unit)? = null
) {

    companion object {
        private const val TAG = "RideOrchestrator"
        private const val RACE_BUDGET_MS = 180_000L
        private const val RACE_UBER_BOOKING_FAILED_KEY = "race_uber_booking_failed"
    }

    private val _result = MutableStateFlow(OrchestratorResult())
    val result: StateFlow<OrchestratorResult> = _result.asStateFlow()

    /**
     * Builds a combined step list that:
     * 1. Reads prices from enabled apps
     * 2. Compares prices and determines the winner
     * 3. Re-opens the winning app and books the ride
     */
    fun buildSteps(config: TaskConfig): List<AutomationStep> {
        Log.i(TAG, "Building steps: enablePickMe=${config.enablePickMe}, enableUber=${config.enableUber}, mode=${config.decisionMode}")

        // Race mode only makes sense when both apps are enabled — otherwise
        // there's nothing to race against. Fall through to the single-app path.
        if (config.decisionMode == DecisionMode.RACE && config.enablePickMe && config.enableUber) {
            return buildRaceSteps(config)
        }

        val steps = mutableListOf<AutomationStep>()

        val pickup = config.pickupAddress

        // Phase 0a: Warm up both apps (launch briefly to trigger process creation)
        if (config.enablePickMe && config.enableUber) {
            steps.add(warmUpApps(config))
        }

        // Phase 0b: Force-close both apps so they start from a clean state
        steps.add(forceCloseApps(config))

        // Phase 1: Read prices from both apps
        if (config.enablePickMe) {
            steps.addAll(PickMeScript.buildSteps(context, config.destinationAddress, config.rideType, pickup))
            steps.add(returnToHome())
        }

        if (config.enableUber) {
            steps.addAll(UberScript.buildSteps(context, config.destinationAddress, config.rideType, pickup))
            steps.add(returnToHome())
        }

        // Phase 2: Compare prices
        if (config.enablePickMe && config.enableUber) {
            steps.add(comparePrices(config.decisionMode))
        } else if (config.enablePickMe) {
            steps.add(setWinner(RideApp.PICKME))
        } else {
            steps.add(setWinner(RideApp.UBER))
        }

        // Phase 3: Book the winner
        // The comparison overlay auto-dismisses after 8s and is hidden during
        // screenshots so it doesn't interfere with OCR-based booking taps.
        if (config.enablePickMe) {
            steps.addAll(buildConditionalBookingSteps(
                RideApp.PICKME,
                PickMeScript.buildQuickBookingSteps(context)
            ))
        }
        if (config.enableUber) {
            steps.addAll(buildConditionalBookingSteps(
                RideApp.UBER,
                UberScript.buildQuickBookingSteps(context, config.rideType, config.destinationAddress, autoBypassSomeoneElse)
            ))
        }

        // Phase 4: Auto-close apps after booking (if enabled)
        if (autoCloseApps) {
            steps.add(closeAppsAfterBooking(config))
        }

        return steps
    }

    /**
     * Wraps each booking step so it only runs if this app is the winner.
     * Every step independently checks collectedData["winner"] — the single
     * source of truth — so the decision never depends on mutable closure state.
     */
    private fun buildConditionalBookingSteps(
        app: RideApp,
        bookingSteps: List<AutomationStep>
    ): List<AutomationStep> {
        // Flag used ONLY by waitCondition (which can't access stepContext) to
        // short-circuit waits for the non-winner.  The action always re-verifies
        // against collectedData["winner"] independently.
        val skipWait = object { @Volatile var value = false }

        val gateStep = AutomationStep(
            name = "[${app.displayName}] Check winner",
            waitCondition = { true },
            timeoutMs = 2_000,
            delayAfterMs = 0,
            action = { _, stepContext ->
                val winner = stepContext.collectedData["winner"]
                val isWinner = (winner == app.displayName)
                skipWait.value = !isWinner
                Log.i(TAG, "[${app.displayName}] Gate check: collectedData[winner]='$winner', " +
                        "app.displayName='${app.displayName}', isWinner=$isWinner")
                if (isWinner) {
                    StepResult.Success
                } else {
                    StepResult.Skip("Not the winner (winner=$winner)")
                }
            }
        )

        val wrappedSteps = bookingSteps.map { step ->
            AutomationStep(
                name = "[${app.displayName}] ${step.name}",
                waitCondition = { root ->
                    if (skipWait.value) {
                        true // Not the winner — pass through so action can skip
                    } else {
                        step.waitCondition(root) // Winner — use original wait
                    }
                },
                timeoutMs = step.timeoutMs,
                delayAfterMs = step.delayAfterMs,
                delayBeforeMs = step.delayBeforeMs,
                maxRetries = step.maxRetries,
                action = { root, stepContext ->
                    // Always verify against the authoritative source
                    val winner = stepContext.collectedData["winner"]
                    if (winner != app.displayName) {
                        Log.d(TAG, "[${app.displayName}] Skipping '${step.name}': winner=$winner")
                        StepResult.Skip("Not the winner (winner=$winner)")
                    } else {
                        step.action(root, stepContext)
                    }
                }
            )
        }

        return listOf(gateStep) + wrappedSteps
    }

    /**
     * Warm up the SECOND app by launching it briefly. This loads app code into
     * the filesystem page cache so the subsequent launch is faster.
     * Only the second app benefits — the first app cold-starts regardless.
     * PickMe runs first, so we warm up Uber (and vice versa).
     */
    private fun warmUpApps(config: TaskConfig) = AutomationStep(
        name = "Warm up second app",
        waitCondition = { true },
        timeoutMs = 8_000,
        action = { _, _ ->
            val service = AutomataAccessibilityService.instance.value
            if (service != null) {
                // PickMe runs first in the script, so warm up Uber (the second app)
                // If only one app is enabled, this step is skipped entirely (see buildSteps)
                val secondApp = if (config.enablePickMe) RideApp.UBER else RideApp.PICKME
                Log.i(TAG, "Warming up ${secondApp.displayName} (runs second)")
                AutomationEngine.launchApp(context, secondApp.packageName)
                kotlinx.coroutines.delay(1500)
                com.jayathu.automata.engine.ActionExecutor.pressHome(service)
                kotlinx.coroutines.delay(300)
                Log.i(TAG, "${secondApp.displayName} warmed up, code cached in memory")
                StepResult.Success
            } else {
                StepResult.Failure("Accessibility service not available")
            }
        }
    )

    /**
     * Force-close PickMe and Uber so they start fresh from their home screens.
     */
    private fun forceCloseApps(config: TaskConfig) = AutomationStep(
        name = "Force-close apps",
        waitCondition = { true },
        timeoutMs = 5_000,
        delayAfterMs = 1500,
        action = { _, _ ->
            if (config.enablePickMe) {
                AutomationEngine.forceCloseApp(context, RideApp.PICKME.packageName)
            }
            if (config.enableUber) {
                AutomationEngine.forceCloseApp(context, RideApp.UBER.packageName)
            }
            // Press home to ensure the launcher is the active window.
            // Without this, rootInActiveWindow may return null after killing processes,
            // causing the next step to timeout waiting for a root node.
            val service = AutomataAccessibilityService.instance.value
            if (service != null) {
                com.jayathu.automata.engine.ActionExecutor.pressHome(service)
            }
            Log.i(TAG, "Force-closed enabled apps, ready for fresh start")
            StepResult.Success
        }
    )

    private fun returnToHome() = AutomationStep(
        name = "Return to home screen",
        waitCondition = { true },
        timeoutMs = 3_000,
        delayAfterMs = 500,
        action = { _, _ ->
            val service = AutomataAccessibilityService.instance.value
            if (service != null) {
                com.jayathu.automata.engine.ActionExecutor.pressHome(service)
                StepResult.Success
            } else {
                StepResult.Failure("Accessibility service not available")
            }
        }
    )

    private fun closeAppsAfterBooking(config: TaskConfig) = AutomationStep(
        name = "Close apps after booking",
        waitCondition = { true },
        timeoutMs = 5_000,
        delayBeforeMs = 3000,
        action = { _, _ ->
            if (config.enablePickMe) {
                AutomationEngine.forceCloseApp(context, RideApp.PICKME.packageName)
            }
            if (config.enableUber) {
                AutomationEngine.forceCloseApp(context, RideApp.UBER.packageName)
            }
            Log.i(TAG, "Auto-closed apps after booking")
            StepResult.Success
        }
    )

    private fun setWinner(app: RideApp) = AutomationStep(
        name = "Set winner: ${app.displayName}",
        waitCondition = { true },
        timeoutMs = 2_000,
        action = { _, stepContext ->
            stepContext.collectedData["winner"] = app.displayName
            Log.i(TAG, "Only ${app.displayName} enabled, setting as winner")
            onComparisonReady?.invoke(stepContext.collectedData.toMap())
            StepResult.SuccessWithData("winner", app.displayName)
        }
    )

    private fun comparePrices(decisionMode: DecisionMode) = AutomationStep(
        name = "Compare prices",
        waitCondition = { true },
        timeoutMs = 2_000,
        action = { _, stepContext ->
            val pickMeRaw = stepContext.collectedData["pickme_price"]
            val uberRaw = stepContext.collectedData["uber_price"]
            val pickMeEtaRaw = stepContext.collectedData["pickme_eta"]
            val uberEtaRaw = stepContext.collectedData["uber_eta"]

            var pickMePrice = pickMeRaw?.toDoubleOrNull()
            var uberPrice = uberRaw?.toDoubleOrNull()

            // Sanity check: Sri Lankan ride prices are typically 100–99,999 LKR.
            // A price below 50 is almost certainly an OCR misread (e.g., comma read as dot).
            if (pickMePrice != null && pickMePrice < 50) {
                Log.w(TAG, "PickMe price suspiciously low ($pickMePrice from '$pickMeRaw'), discarding")
                pickMePrice = null
            }
            if (uberPrice != null && uberPrice < 50) {
                Log.w(TAG, "Uber price suspiciously low ($uberPrice from '$uberRaw'), discarding")
                uberPrice = null
            }
            val pickMeEta = pickMeEtaRaw?.toIntOrNull()
            val uberEta = uberEtaRaw?.toIntOrNull()

            Log.i(TAG, "Price comparison - PickMe: raw='$pickMeRaw' parsed=$pickMePrice, Uber: raw='$uberRaw' parsed=$uberPrice")
            Log.i(TAG, "ETA comparison - PickMe: ${pickMeEta ?: "N/A"} min, Uber: ${uberEta ?: "N/A"} min")
            Log.i(TAG, "Decision mode: $decisionMode")

            val pricesEqual = pickMePrice != null && uberPrice != null && pickMePrice == uberPrice
            val etasEqual = pickMeEta != null && uberEta != null && pickMeEta == uberEta

            data class Decision(val winner: RideApp, val reason: String)

            val decision: Decision? = when {
                pickMePrice != null && uberPrice != null -> {
                    when (decisionMode) {
                        DecisionMode.CHEAPEST -> {
                            when {
                                pickMePrice < uberPrice -> Decision(RideApp.PICKME, "save Rs ${String.format("%.0f", uberPrice - pickMePrice)}")
                                uberPrice < pickMePrice -> Decision(RideApp.UBER, "save Rs ${String.format("%.0f", pickMePrice - uberPrice)}")
                                // Prices tied, fall back to fastest
                                pickMeEta != null && uberEta != null && pickMeEta < uberEta ->
                                    Decision(RideApp.PICKME, "same price, ${uberEta - pickMeEta} min faster")
                                pickMeEta != null && uberEta != null && uberEta < pickMeEta ->
                                    Decision(RideApp.UBER, "same price, ${pickMeEta - uberEta} min faster")
                                // Both price and ETA tied (or no ETA), use preferred app
                                else -> Decision(preferredApp, if (etasEqual) "same price and ETA" else "same price")
                            }
                        }
                        DecisionMode.FASTEST -> {
                            when {
                                pickMeEta != null && uberEta != null && pickMeEta < uberEta ->
                                    Decision(RideApp.PICKME, "${uberEta - pickMeEta} min faster")
                                pickMeEta != null && uberEta != null && uberEta < pickMeEta ->
                                    Decision(RideApp.UBER, "${pickMeEta - uberEta} min faster")
                                // ETAs tied, fall back to cheapest
                                etasEqual && pickMePrice < uberPrice ->
                                    Decision(RideApp.PICKME, "same ETA, save Rs ${String.format("%.0f", uberPrice - pickMePrice)}")
                                etasEqual && uberPrice < pickMePrice ->
                                    Decision(RideApp.UBER, "same ETA, save Rs ${String.format("%.0f", pickMePrice - uberPrice)}")
                                // Both ETA and price tied, use preferred app
                                etasEqual && pricesEqual ->
                                    Decision(preferredApp, "same ETA and price")
                                // Only one ETA available
                                pickMeEta != null -> Decision(RideApp.PICKME, "only ETA available")
                                uberEta != null -> Decision(RideApp.UBER, "only ETA available")
                                // No ETA from either, fall back to cheapest
                                else -> {
                                    Log.i(TAG, "No ETA available, falling back to cheapest")
                                    if (pickMePrice <= uberPrice) Decision(RideApp.PICKME, "no ETA, cheapest")
                                    else Decision(RideApp.UBER, "no ETA, cheapest")
                                }
                            }
                        }
                        // RACE never reaches here — buildSteps routes it to buildRaceSteps.
                        // Treat it as CHEAPEST if it somehow does (defensive only).
                        DecisionMode.RACE -> {
                            if (pickMePrice <= uberPrice) Decision(RideApp.PICKME, "race fallback")
                            else Decision(RideApp.UBER, "race fallback")
                        }
                    }
                }
                pickMePrice != null -> {
                    Log.i(TAG, "Only PickMe price available ($pickMePrice), Uber price missing")
                    Decision(RideApp.PICKME, "only option")
                }
                uberPrice != null -> {
                    Log.i(TAG, "Only Uber price available ($uberPrice), PickMe price missing")
                    Decision(RideApp.UBER, "only option")
                }
                else -> null
            }

            val winner = decision?.winner

            _result.value = OrchestratorResult(
                pickMePrice = pickMePrice,
                uberPrice = uberPrice,
                pickMeEta = pickMeEta,
                uberEta = uberEta,
                winner = winner
            )

            if (decision != null) {
                val winnerName = decision.winner.displayName
                val reason = decision.reason

                stepContext.collectedData["winner"] = winnerName
                stepContext.collectedData["winner_summary"] = "$winnerName ($reason)"
                stepContext.collectedData["decision_mode"] = decisionMode.name
                stepContext.collectedData["decision_reason"] = reason
                Log.i(TAG, "Winner: $winnerName ($reason)")

                // Fire heads-up popup notification with comparison results
                onComparisonReady?.invoke(stepContext.collectedData.toMap())

                StepResult.SuccessWithData("winner_summary", "$winnerName ($reason)")
            } else {
                StepResult.Failure("Could not determine prices from either app")
            }
        }
    )

    // ────────────────────────────────────────────────────────────────────────
    // Race mode
    // ────────────────────────────────────────────────────────────────────────

    /**
     * Race mode: book BOTH apps sequentially (PickMe first, Uber second), then
     * watch for the first confirmation notification. Winner keeps the ride;
     * loser's ride is auto-cancelled. On timeout, both are cancelled.
     */
    private fun buildRaceSteps(config: TaskConfig): List<AutomationStep> {
        val steps = mutableListOf<AutomationStep>()

        // Phase 0: Notification access is a hard prerequisite — fail before any
        // booking taps if the listener isn't connected. Warm-up and force-close
        // run AFTER the gate so we don't needlessly disturb the user's state
        // when we'll just fail immediately.
        steps.add(raceCheckNotificationAccess())

        // Phase 0a: Arm the notification watcher BEFORE any booking happens.
        // Drivers can accept a ride during the 15–30 s it takes to book the
        // second app; that early confirmation must be preserved so the
        // watcher picks it up instead of waiting 3 minutes for a fresh one.
        steps.add(raceArmNotificationWatcher())

        // Phase 0b/0c: warm up + force-close (reuse existing helpers).
        steps.add(warmUpApps(config))
        steps.add(forceCloseApps(config))

        val pickup = config.pickupAddress

        // Phase 1a: Book PickMe from home (no price read).
        steps.addAll(
            PickMeScript.buildBookingSteps(context, config.destinationAddress, config.rideType, pickup)
        )
        steps.add(returnToHome())

        // Phase 1b: Book Uber from home (no price read). Wrapped so that if
        // Uber's booking flow fails anywhere, the whole chain soft-fails and
        // we redirect to cancel PickMe (which is already booked) instead of
        // aborting and leaving PickMe active.
        steps.addAll(
            UberScript.buildBookingSteps(
                context,
                config.destinationAddress,
                config.rideType,
                pickup,
                autoBypassSomeoneElse
            ).map { it.copy(softFailKey = RACE_UBER_BOOKING_FAILED_KEY) }
        )
        steps.add(returnToHome())

        // Phase 1c: Detect Uber booking failure and re-route the race to
        // cancel PickMe. Without this, raceWatchStep would wait 180 s for an
        // Uber notification that will never arrive, and PickMe would remain
        // an active ride the user didn't actually want.
        steps.add(raceHandleUberBookingFailure())

        // Phase 1d: Bring Automata to the foreground so the user sees
        // "Automation Running: Watch for first driver match" on the dashboard
        // (with the floating pill on top) instead of a silent home screen.
        steps.add(raceBringOurAppToForeground())

        // Phase 2: Watch both apps' notifications, first-to-confirm wins.
        steps.add(raceWatchStep())

        // Phase 3: Gated cancel chains for loser (runs if loser == this app OR "BOTH").
        steps.addAll(buildLoserCancelSteps(RideApp.PICKME, PickMeScript.buildCancelSteps(context)))
        steps.addAll(buildLoserCancelSteps(RideApp.UBER, UberScript.buildCancelSteps(context)))

        // Phase 4: Final outcome — if race timed out with no winner, fail.
        steps.add(raceFinalOutcome())

        // Phase 5: Land the user on the winner's app so they see their
        // confirmed ride. Skipped automatically when there is no winner
        // (race timeout / Uber booking failure).
        steps.add(raceForegroundWinnerApp())

        // Note: autoCloseApps is intentionally NOT honored in race mode —
        // the whole point of race is to leave the user on the winner's
        // ride-confirmed screen.

        return steps
    }

    private fun raceCheckNotificationAccess() = AutomationStep(
        name = "Check notification access",
        waitCondition = { true },
        timeoutMs = 8_000,
        action = { _, _ ->
            // System-level grant check — tells us whether the user has toggled
            // "Notification access" ON in Settings. This is authoritative; the
            // isConnected flag only flips true AFTER Android binds the service,
            // which can lag several seconds after an app install/update/restart.
            if (!RideNotificationListener.hasNotificationAccess(context)) {
                Log.w(TAG, "[race] Notification access not granted in system settings")
                return@AutomationStep StepResult.Failure("RACE_NOTIF_ACCESS_REQUIRED")
            }

            // Access granted. If the listener isn't bound yet, ask the system
            // to rebind and poll briefly for the connection to come up.
            if (RideNotificationListener.isConnected.value) {
                return@AutomationStep StepResult.Success
            }

            Log.i(TAG, "[race] Access granted but listener not bound — requesting rebind")
            RideNotificationListener.tryRebind(context)

            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline) {
                if (RideNotificationListener.isConnected.value) {
                    Log.i(TAG, "[race] Listener bound after rebind")
                    return@AutomationStep StepResult.Success
                }
                delay(200)
            }

            // Access is granted in settings but the bind never came through.
            // Proceeding would silently time out the race, so fail loudly —
            // the user can toggle access off/on to force a rebind.
            Log.w(TAG, "[race] Listener never bound after 5 s rebind window")
            StepResult.Failure("RACE_NOTIF_LISTENER_NOT_BOUND")
        }
    )

    /**
     * Drops any leftover confirmation state (from a prior run or pre-existing
     * notifications). Runs BEFORE any booking so that confirmations arriving
     * during the booking phase are captured by the listener and seen by
     * raceWatchStep, rather than wiped just before the wait begins.
     */
    private fun raceArmNotificationWatcher() = AutomationStep(
        name = "Arm race notification watcher",
        waitCondition = { true },
        timeoutMs = 2_000,
        delayAfterMs = 0,
        action = { _, _ ->
            // Drop in-memory state from a prior run.
            RideNotificationListener.clearConfirmation()
            RideNotificationListener.clearPickMeNoVehicle()
            // Dismiss any stale PickMe/Uber notifications still in the tray
            // from a previous ride. Without this, the apps can bump or update
            // an old "Booking confirmed" / "Pick up in N minutes" during our
            // race window, re-firing onNotificationPosted with matching text
            // and causing a false winner.
            RideNotificationListener.clearActiveRideAppNotifications()
            Log.i(TAG, "[race] Armed — listener will capture confirmations from this point onward")
            StepResult.Success
        }
    )

    /**
     * Runs after Uber's (wrapped) booking chain. If Uber booking failed
     * anywhere, PickMe is live and unwanted — mark PickMe as the loser so the
     * existing PickMe cancel chain runs, and skip the race watch.
     */
    private fun raceHandleUberBookingFailure() = AutomationStep(
        name = "Check Uber booking result",
        waitCondition = { true },
        timeoutMs = 2_000,
        delayAfterMs = 0,
        action = { _, ctx ->
            val reason = ctx.collectedData[RACE_UBER_BOOKING_FAILED_KEY]
                ?: return@AutomationStep StepResult.Success

            // If PickMe has already confirmed a driver during Uber's booking
            // (fast PickMe accept + slow Uber failure), PickMe wins the race —
            // do NOT cancel PickMe. Set winner/loser accordingly and route
            // downstream (raceForegroundWinnerApp, notification) as if the
            // race resolved normally.
            val confirmation = RideNotificationListener.confirmation.value
            if (confirmation != null && confirmation.app == RideApp.PICKME) {
                Log.i(TAG, "[race] Uber booking failed but PickMe already confirmed — PickMe wins")
                ctx.collectedData["winner"] = RideApp.PICKME.displayName
                ctx.collectedData["loser"] = RideApp.UBER.displayName
                ctx.collectedData["decision_mode"] = DecisionMode.RACE.name
                ctx.collectedData["decision_reason"] = "PickMe confirmed first"
                ctx.collectedData["winner_summary"] = "${RideApp.PICKME.displayName} (first match)"
                _result.value = OrchestratorResult(winner = RideApp.PICKME)
                onComparisonReady?.invoke(ctx.collectedData.toMap())
                return@AutomationStep StepResult.Success
            }

            // No PickMe confirmation — Uber's failure is a genuine race
            // failure. PickMe is stranded; cancel it.
            Log.w(TAG, "[race] Uber booking failed (reason=$reason) — cancelling PickMe")
            ctx.collectedData["loser"] = RideApp.PICKME.displayName
            ctx.collectedData["decision_mode"] = DecisionMode.RACE.name
            ctx.collectedData["decision_reason"] = "Uber booking failed"
            _result.value = OrchestratorResult(error = "Uber booking failed: $reason")
            onComparisonReady?.invoke(ctx.collectedData.toMap())
            StepResult.Success
        }
    )

    /**
     * Bring our own app to the foreground so the user can see the race-in-
     * progress UI (dashboard "Automation Running" card + floating pill).
     * Skipped if Uber booking already failed — in that case we head straight
     * into the PickMe cancel chain and foregrounding our app first would be a
     * pointless flash before PickMe is brought forward for cancellation.
     */
    private fun raceBringOurAppToForeground() = AutomationStep(
        name = "Show race progress",
        waitCondition = { true },
        timeoutMs = 3_000,
        delayAfterMs = 500,
        action = { _, ctx ->
            if (ctx.collectedData[RACE_UBER_BOOKING_FAILED_KEY] != null) {
                return@AutomationStep StepResult.Skip("Uber booking failed — skipping race UI")
            }
            val launched = AutomationEngine.bringOwnAppToForeground(context)
            if (!launched) {
                Log.w(TAG, "[race] Could not bring Automata to foreground — user will see home screen during race")
            }
            StepResult.Success
        }
    )

    /**
     * After the race resolves and the loser has been cancelled, bring the
     * winner's app to the foreground so the user lands on their confirmed
     * ride. No-op if there was no winner (race timeout / Uber booking
     * failure) — those paths already surface errors to the user.
     */
    private fun raceForegroundWinnerApp() = AutomationStep(
        name = "Open winning app",
        waitCondition = { true },
        timeoutMs = 3_000,
        delayBeforeMs = 500,
        action = { _, ctx ->
            val winnerName = ctx.collectedData["winner"]
                ?: return@AutomationStep StepResult.Skip("No winner to foreground")
            val winner = when (winnerName) {
                RideApp.PICKME.displayName -> RideApp.PICKME
                RideApp.UBER.displayName -> RideApp.UBER
                else -> return@AutomationStep StepResult.Skip("Unknown winner: $winnerName")
            }
            AutomationEngine.bringToForeground(context, winner.packageName)
            Log.i(TAG, "[race] Brought ${winner.displayName} to foreground")
            StepResult.Success
        }
    )

    private fun raceWatchStep() = AutomationStep(
        name = "Watch for first driver match",
        waitCondition = { true },
        timeoutMs = RACE_BUDGET_MS + 20_000L,
        delayAfterMs = 0,
        action = { _, ctx ->
            // If Uber never got booked, there's no race — PickMe is already
            // being cancelled by the loser chain; skip waiting for a
            // notification that will never come.
            if (ctx.collectedData[RACE_UBER_BOOKING_FAILED_KEY] != null) {
                return@AutomationStep StepResult.Skip("Uber booking failed — no race to watch")
            }
            // Do NOT clear confirmation here — the watcher was armed before
            // bookings began. If a driver already matched during the booking
            // phase, _confirmation is already non-null and the check below
            // fires immediately on the first iteration.
            Log.i(TAG, "[race] Watching for first driver match (budget=${RACE_BUDGET_MS}ms)")

            // Poll both flows: a confirmation from either app wins the race,
            // and a PickMe "no vehicle found" notification triggers an inline
            // re-tap of the search button in PickMe so the search continues.
            // We can't use a single filterNotNull().first() any more because
            // we have two independent signals to observe.
            val deadline = System.currentTimeMillis() + RACE_BUDGET_MS
            while (System.currentTimeMillis() < deadline) {
                val confirmation = RideNotificationListener.confirmation.value
                if (confirmation != null) {
                    val winner = confirmation.app
                    val loser = if (winner == RideApp.PICKME) RideApp.UBER else RideApp.PICKME
                    Log.i(TAG, "[race] Winner: ${winner.displayName} — loser: ${loser.displayName}")
                    ctx.collectedData["winner"] = winner.displayName
                    ctx.collectedData["loser"] = loser.displayName
                    ctx.collectedData["decision_mode"] = DecisionMode.RACE.name
                    ctx.collectedData["decision_reason"] = "first driver match"
                    ctx.collectedData["winner_summary"] = "${winner.displayName} (first match)"
                    _result.value = OrchestratorResult(winner = winner)
                    onComparisonReady?.invoke(ctx.collectedData.toMap())
                    return@AutomationStep StepResult.SuccessWithData("winner", winner.displayName)
                }

                val noVehicleMsg = RideNotificationListener.pickMeNoVehicle.value
                if (noVehicleMsg != null) {
                    Log.w(TAG, "[race] PickMe no-vehicle: '$noVehicleMsg' — re-tapping search")
                    // Clear FIRST so a fresh notification during retry is
                    // observed on the next iteration instead of racing us.
                    RideNotificationListener.clearPickMeNoVehicle()
                    retrySearchInPickMe()
                }

                delay(500)
            }

            Log.w(TAG, "[race] Timed out — neither app matched a driver")
            ctx.collectedData["race_timeout"] = "true"
            ctx.collectedData["loser"] = "BOTH"
            _result.value = OrchestratorResult(error = "No driver matched within budget")
            onComparisonReady?.invoke(ctx.collectedData.toMap())
            StepResult.Success
        }
    )

    /**
     * Foreground PickMe and tap the retry-search button after a "no vehicle
     * found" notification. The exact button label varies with PickMe's UI
     * state (delay-due-to-high-demand vs. hard failure vs. dismissed toast),
     * so we try several candidates and log which one hits. Leaves PickMe in
     * the foreground — the floating pill overlay stays visible on top so the
     * user still sees the race is in progress.
     */
    private suspend fun retrySearchInPickMe() {
        val service = AutomataAccessibilityService.instance.value ?: return
        AutomationEngine.bringToForeground(context, RideApp.PICKME.packageName)
        delay(2000)

        val root = service.getRootNode()
        if (root == null) {
            Log.w(TAG, "[race] No root node — cannot re-tap PickMe search")
            return
        }

        val candidates = listOf(
            "Search again",
            "Try again",
            "Retry",
            "Search",
            "Continue searching",
            "OK"
        )

        // Accessibility first — cheapest and most accurate when it works.
        for (label in candidates) {
            val node = NodeFinder.findByText(root, label, exact = true)
                ?: NodeFinder.findByText(root, label)
            if (node != null && ActionExecutor.click(node)) {
                Log.i(TAG, "[race] Tapped PickMe '$label' via accessibility")
                return
            }
        }

        // OCR fallback — needed for Flutter-based PickMe surfaces where the
        // accessibility tree is often empty of text.
        val ocr = ScreenReader.captureAndRead(service)
        if (ocr != null) {
            for (label in candidates) {
                val blocks = ScreenReader.findTextBlocks(ocr, label)
                if (blocks.isNotEmpty() && blocks.first().bounds != null) {
                    val b = blocks.first().bounds!!
                    Log.i(TAG, "[race] Tapped PickMe '$label' via OCR at (${b.centerX()}, ${b.centerY()})")
                    ActionExecutor.tapAtCoordinates(service, b.centerX().toFloat(), b.centerY().toFloat())
                    return
                }
            }
            Log.w(TAG, "[race] No known retry button on PickMe screen. OCR head: ${ocr.fullText.take(200)}")
        } else {
            Log.w(TAG, "[race] No OCR result — cannot locate PickMe retry button")
        }
    }

    /**
     * Gate cancel steps behind collectedData["loser"] — mirrors
     * buildConditionalBookingSteps but on the loser side.
     */
    private fun buildLoserCancelSteps(
        app: RideApp,
        cancelSteps: List<AutomationStep>
    ): List<AutomationStep> {
        val skipWait = object { @Volatile var value = true }

        val gateStep = AutomationStep(
            name = "[${app.displayName}] Check loser",
            waitCondition = { true },
            timeoutMs = 2_000,
            delayAfterMs = 0,
            action = { _, ctx ->
                val loser = ctx.collectedData["loser"]
                val shouldCancel = (loser == app.displayName || loser == "BOTH")
                skipWait.value = !shouldCancel
                Log.i(TAG, "[${app.displayName}] Loser gate: loser='$loser', shouldCancel=$shouldCancel")
                if (shouldCancel) StepResult.Success
                else StepResult.Skip("Not the loser (loser=$loser)")
            }
        )

        // Soft-fail key ensures a failed cancel step doesn't abort the entire
        // race — the sequencer marks the chain failed, skips the rest of the
        // cancel steps, and lets raceFinalOutcome + raceForegroundWinnerApp
        // still run so the user reliably lands on the winner's ride screen.
        val softFailKey = "RACE_LOSER_CANCEL_FAILED_${app.displayName}"
        val wrapped = cancelSteps.map { step ->
            AutomationStep(
                name = "[${app.displayName}] ${step.name}",
                waitCondition = { root ->
                    if (skipWait.value) true else step.waitCondition(root)
                },
                timeoutMs = step.timeoutMs,
                delayAfterMs = step.delayAfterMs,
                delayBeforeMs = step.delayBeforeMs,
                maxRetries = step.maxRetries,
                softFailKey = softFailKey,
                action = { root, ctx ->
                    val loser = ctx.collectedData["loser"]
                    if (loser != app.displayName && loser != "BOTH") {
                        StepResult.Skip("Not the loser (loser=$loser)")
                    } else {
                        step.action(root, ctx)
                    }
                }
            )
        }
        return listOf(gateStep) + wrapped
    }

    private fun raceFinalOutcome() = AutomationStep(
        name = "Finalize race outcome",
        waitCondition = { true },
        timeoutMs = 2_000,
        action = { _, ctx ->
            val uberReason = ctx.collectedData[RACE_UBER_BOOKING_FAILED_KEY]
            val winner = ctx.collectedData["winner"]
            when {
                // Uber failed AND PickMe confirmed → PickMe wins, not a race
                // failure. raceHandleUberBookingFailure set winner=PickMe in
                // that branch specifically to make this call correct.
                winner != null -> StepResult.Success
                uberReason != null -> StepResult.Failure("RACE_UBER_BOOKING_FAILED:$uberReason")
                ctx.collectedData["race_timeout"] == "true" -> StepResult.Failure("RACE_NO_MATCH")
                else -> StepResult.Success
            }
        }
    )
}
