package com.jayathu.automata.diagnostics

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.sqrt

/**
 * Fires [onShake] when the accelerometer reports a hard shake. Requires the
 * total acceleration to exceed [SHAKE_THRESHOLD_G] a few times in quick
 * succession so one bump (putting the phone down, a pothole) does not
 * trigger it.
 */
class ShakeDetector(private val onShake: () -> Unit) : SensorEventListener {

    companion object {
        private const val SHAKE_THRESHOLD_G = 2.7f
        private const val SHAKE_WINDOW_MS = 600L
        // A single impact spikes several samples within a few ms; requiring
        // spaced-out spikes means an actual back-and-forth shake
        private const val MIN_SPIKE_GAP_MS = 100L
        private const val SHAKES_REQUIRED = 2
        private const val COOLDOWN_MS = 2000L
    }

    private val shakeTimestamps = mutableListOf<Long>()
    private var lastTriggerTime = 0L

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return

        val gX = event.values[0] / SensorManager.GRAVITY_EARTH
        val gY = event.values[1] / SensorManager.GRAVITY_EARTH
        val gZ = event.values[2] / SensorManager.GRAVITY_EARTH
        val gForce = sqrt(gX * gX + gY * gY + gZ * gZ)

        if (gForce < SHAKE_THRESHOLD_G) return

        val now = System.currentTimeMillis()
        if (now - lastTriggerTime < COOLDOWN_MS) return
        if (shakeTimestamps.isNotEmpty() && now - shakeTimestamps.last() < MIN_SPIKE_GAP_MS) return

        shakeTimestamps.add(now)
        shakeTimestamps.retainAll { now - it <= SHAKE_WINDOW_MS }

        if (shakeTimestamps.size >= SHAKES_REQUIRED) {
            shakeTimestamps.clear()
            lastTriggerTime = now
            onShake()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
