package com.jayathu.automata.engine

import android.view.accessibility.AccessibilityNodeInfo

data class AutomationStep(
    val name: String,
    val waitCondition: (root: AccessibilityNodeInfo) -> Boolean,
    val action: suspend (root: AccessibilityNodeInfo, context: StepContext) -> StepResult,
    val timeoutMs: Long = 10_000,
    val maxRetries: Int = 2,
    val delayBeforeMs: Long = 0,
    val delayAfterMs: Long = 300,
    // When non-null: Failure / TimedOut outcomes no longer abort the sequence.
    // The step is recorded as soft-failed, the reason is written to
    // collectedData[softFailKey] so downstream steps can react, and the run
    // continues. Additionally, once any step with a given softFailKey has
    // failed, subsequent steps carrying the *same* softFailKey are skipped
    // instantly (no wait, no retries) — this lets a booking chain
    // short-circuit without eating N × timeoutMs of dead waiting.
    val softFailKey: String? = null,
    // Marks this step as a target for StepResult.RestartFrom. A later step
    // that returns RestartFrom(anchor) sends the sequencer back here.
    val anchor: String? = null
)

data class StepContext(
    var stepIndex: Int,
    val totalSteps: Int,
    val collectedData: MutableMap<String, String> = mutableMapOf(),
    val failedSoftChains: MutableSet<String> = mutableSetOf(),
    // How many times each anchor has been restarted from during this run.
    val restartCounts: MutableMap<String, Int> = mutableMapOf()
)

sealed class StepResult {
    data object Success : StepResult()
    data class SuccessWithData(val key: String, val value: String) : StepResult()
    data class Retry(val reason: String) : StepResult()
    data class Failure(val reason: String) : StepResult()
    data class Skip(val reason: String) : StepResult()

    /**
     * Jump back to the nearest earlier (or current) step whose
     * [AutomationStep.anchor] equals [anchor] and run the flow again from
     * there. Use it when the target app lands in a state that only a fresh
     * pass through several steps can fix. Bounded: after [maxRestarts]
     * restarts to the same anchor in one run, it is treated as
     * Failure([reason]).
     */
    data class RestartFrom(
        val anchor: String,
        val reason: String,
        val maxRestarts: Int = 2
    ) : StepResult()
}
