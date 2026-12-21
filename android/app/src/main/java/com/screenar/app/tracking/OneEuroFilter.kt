package com.screenar.app.tracking

import kotlin.math.PI
import kotlin.math.abs

/**
 * Adaptive low-latency One-Euro Filter (Casiez et al.) with optional gyroscope feed-forward
 * (`predictedPrevX`) so pure camera rotation incurs 0.0 ms phase lag while static jitter stays
 * smoothly suppressed.
 */
class OneEuroFilter(
    var minCutoff: Double = 2.0,
    var beta: Double = 60.0,
    var dCutoff: Double = 2.5
) {
    private var initialized = false
    private var lastTimeSec = 0.0
    private var prevX = 0.0
    private var prevDx = 0.0

    fun reset() {
        initialized = false
    }

    fun snapState(x: Double, timestampSec: Double) {
        initialized = true
        lastTimeSec = timestampSec
        prevX = x
        prevDx = 0.0
    }

    fun filter(x: Double, timestampSec: Double, predictedPrevX: Double? = null): Double {
        if (!initialized) {
            initialized = true
            lastTimeSec = timestampSec
            prevX = x
            prevDx = 0.0
            return x
        }
        val dt = (timestampSec - lastTimeSec).coerceIn(1.0 / 240.0, 0.25)
        lastTimeSec = timestampSec

        val basePrev = predictedPrevX ?: prevX
        val dx = (x - basePrev) / dt
        val aD = smoothingFactor(dt, dCutoff)
        val dxHat = aD * dx + (1.0 - aD) * prevDx
        prevDx = dxHat

        val cutoff = minCutoff + beta * abs(dxHat)
        val a = smoothingFactor(dt, cutoff)
        val xHat = a * x + (1.0 - a) * basePrev
        prevX = xHat
        return xHat
    }

    private fun smoothingFactor(dt: Double, cutoff: Double): Double {
        val r = 2.0 * PI * cutoff * dt
        return r / (r + 1.0)
    }
}
