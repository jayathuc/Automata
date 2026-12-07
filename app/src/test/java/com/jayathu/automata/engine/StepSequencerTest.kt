package com.jayathu.automata.engine

import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StepSequencerTest {

    private val root = AccessibilityNodeInfo()
    private val sequencer = StepSequencer(rootProvider = { root }, onBackOut = {})

    private fun step(
        name: String,
        anchor: String? = null,
        maxRetries: Int = 0,
        softFailKey: String? = null,
        action: suspend (StepContext) -> StepResult
    ) = AutomationStep(
        name = name,
        waitCondition = { true },
        action = { _, ctx -> action(ctx) },
        timeoutMs = 1_000,
        maxRetries = maxRetries,
        delayAfterMs = 0,
        softFailKey = softFailKey,
        anchor = anchor
    )

    @Test
    fun restartFrom_reruns_steps_from_the_anchor_then_completes() = runBlocking {
        val runs = mutableMapOf<String, Int>()
        fun hit(name: String) = (runs.merge(name, 1, Int::plus) ?: 1)

        val steps = listOf(
            step("Launch") { hit("Launch"); StepResult.Success },
            step("Open search", anchor = "search") { hit("Open search"); StepResult.Success },
            step("Enter pickup") { hit("Enter pickup"); StepResult.Success },
            step("Check") {
                // Unavailable on the first pass only.
                if (hit("Check") == 1) StepResult.RestartFrom("search", "UNAVAILABLE")
                else StepResult.SuccessWithData("price", "500")
            }
        )

        val result = sequencer.execute(steps)

        assertEquals(AutomationResult.Success(mapOf("price" to "500")), result)
        assertEquals(1, runs["Launch"])
        assertEquals(2, runs["Open search"])
        assertEquals(2, runs["Enter pickup"])
        assertEquals(2, runs["Check"])
    }

    @Test
    fun restartFrom_fails_with_its_reason_once_the_budget_is_spent() = runBlocking {
        var anchorRuns = 0
        val steps = listOf(
            step("Open search", anchor = "search") { anchorRuns++; StepResult.Success },
            step("Check") { StepResult.RestartFrom("search", "UNAVAILABLE", maxRestarts = 2) }
        )

        val result = sequencer.execute(steps)

        assertEquals(AutomationResult.Failed("Check", "UNAVAILABLE", emptyMap()), result)
        assertEquals("first pass plus two restarts", 3, anchorRuns)
    }

    @Test
    fun restartFrom_without_a_matching_anchor_fails_immediately() = runBlocking {
        var firstRuns = 0
        val steps = listOf(
            step("First", anchor = "other") { firstRuns++; StepResult.Success },
            step("Check") { StepResult.RestartFrom("missing", "NO_ANCHOR") }
        )

        val result = sequencer.execute(steps)

        assertEquals(AutomationResult.Failed("Check", "NO_ANCHOR", emptyMap()), result)
        assertEquals(1, firstRuns)
    }

    @Test
    fun restartFrom_never_jumps_forward_to_a_later_anchor() = runBlocking {
        val steps = listOf(
            step("Check") { StepResult.RestartFrom("later", "FORWARD") },
            step("Later", anchor = "later") { StepResult.Success }
        )

        val result = sequencer.execute(steps)

        assertEquals(AutomationResult.Failed("Check", "FORWARD", emptyMap()), result)
    }

    @Test
    fun anchored_step_can_restart_itself() = runBlocking {
        var runs = 0
        val steps = listOf(
            step("Open search", anchor = "search") {
                runs++
                if (runs < 3) StepResult.RestartFrom("search", "UNAVAILABLE") else StepResult.Success
            }
        )

        val result = sequencer.execute(steps)

        assertEquals(AutomationResult.Success(emptyMap()), result)
        assertEquals(3, runs)
    }

    @Test
    fun restart_budget_resets_for_each_run() = runBlocking {
        val steps = listOf(
            step("Open search", anchor = "search") { StepResult.Success },
            step("Check") { ctx ->
                if ((ctx.restartCounts["search"] ?: 0) < 2) StepResult.RestartFrom("search", "UNAVAILABLE")
                else StepResult.Success
            }
        )

        assertEquals(AutomationResult.Success(emptyMap()), sequencer.execute(steps))
        assertEquals(AutomationResult.Success(emptyMap()), sequencer.execute(steps))
    }

    @Test
    fun soft_fail_chain_still_records_restart_exhaustion_and_continues() = runBlocking {
        val steps = listOf(
            step("Open search", anchor = "search", softFailKey = "pickme") { StepResult.Success },
            step("Check", softFailKey = "pickme") {
                StepResult.RestartFrom("search", "UNAVAILABLE", maxRestarts = 1)
            },
            step("Other app") { StepResult.SuccessWithData("uber", "700") }
        )

        val result = sequencer.execute(steps)

        assertEquals(
            AutomationResult.Success(mapOf("pickme" to "UNAVAILABLE", "uber" to "700")),
            result
        )
    }

    @Test
    fun max_retries_failure_keeps_the_last_retry_reason() = runBlocking {
        var attempt = 0
        val steps = listOf(
            step("Find bar", maxRetries = 1) { attempt++; StepResult.Retry("Search bar not found ($attempt)") }
        )

        val result = sequencer.execute(steps) as AutomationResult.Failed

        assertEquals("Find bar", result.stepName)
        assertEquals("Max retries (1) exceeded: Search bar not found (2)", result.reason)
        assertTrue(attempt == 2)
    }
}
