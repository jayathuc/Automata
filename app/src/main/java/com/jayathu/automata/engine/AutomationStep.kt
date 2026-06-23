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
    // When non-null: Failure / TimedOut outcomes become Skipped instead of
    // aborting the sequence. The reason is written to collectedData[softFailKey]
    // so downstream steps can react. Additionally, once any step with a given
    // softFailKey has failed, subsequent steps carrying the *same* softFailKey
    // are skipped instantly (no wait, no retries) — this lets a booking chain
    // short-circuit without eating N × timeoutMs of dead waiting.
    val softFailKey: String? = null
)

data class StepContext(
    var stepIndex: Int,
    val totalSteps: Int,
    val collectedData: MutableMap<String, String> = mutableMapOf(),
    val failedSoftChains: MutableSet<String> = mutableSetOf()
)

sealed class StepResult {
    data object Success : StepResult()
    data class SuccessWithData(val key: String, val value: String) : StepResult()
    data class Retry(val reason: String) : StepResult()
    data class Failure(val reason: String) : StepResult()
    data class Skip(val reason: String) : StepResult()
}
