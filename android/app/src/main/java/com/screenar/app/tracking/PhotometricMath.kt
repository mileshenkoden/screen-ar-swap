package com.screenar.app.tracking

import kotlin.math.ln
import kotlin.math.max

data class PhotometricFitResult(
    val gainR: Float,
    val gainG: Float,
    val gainB: Float,
    val meanGlareR: Float,
    val meanGlareG: Float,
    val meanGlareB: Float
)

/**
 * Pure-JVM mirror of our GPU `32x20` FBO photometric decomposition math (`C_lin = a * S_lin + R_glare`)
 * plus Camera2 hardware EV100 prior & ISO grain scaling.
 */
object PhotometricMath {

    private const val EPS_VAR = 0.008f

    /** Wave A anti-ghost bounds — must match the GLSL literals in `ArRenderer` (FS_GAIN_1x1 / FS_COMPOSITE). */
    const val MIN_GAIN = 0.65f
    const val MAX_GAIN = 1.25f
    const val MIN_PRIOR_GAIN = 0.68f
    const val MAX_PRIOR_GAIN = 1.15f
    /** Raw residual cap per 32x20 cell (FS_GLARE_RAW / FS_BLUR_V_EMA). */
    const val MAX_RESIDUAL = 0.025f
    /** Uniform scalar black lift actually added in the composite (linear light). */
    const val MAX_BLACK_LIFT = 0.02f

    /** `u_relightMode` values of FS_COMPOSITE. */
    const val RELIGHT_CLEAN = 0
    const val RELIGHT_SOFT = 1

    /**
     * Mirror of the FS_COMPOSITE `if / else if` on `u_relightMode` for one linear channel inside the
     * quad (mask == 1): mode 0 returns the stream pixel untouched (100% opaque), mode 1 the bounded
     * soft relight. Camera pixels are not an input in either branch.
     */
    fun compositeForMode(mode: Int, screenLin: Float, gain: Float, blackLift: Float): Float {
        if (mode == RELIGHT_CLEAN) {
            return screenLin
        } else if (mode == RELIGHT_SOFT) {
            return compositeLinear(screenLin, gain, blackLift)
        } else {
            return screenLin
        }
    }

    fun solveAffineGainAndGlare(
        scrLinearRgb: FloatArray,
        camLinearRgb: FloatArray,
        weights: FloatArray,
        priorGain: Float
    ): PhotometricFitResult {
        val n = weights.size
        var sumW = 0f
        var sumSR = 0f; var sumSG = 0f; var sumSB = 0f
        var sumCR = 0f; var sumCG = 0f; var sumCB = 0f

        for (i in 0 until n) {
            val cr = camLinearRgb[i * 3]
            val cg = camLinearRgb[i * 3 + 1]
            val cb = camLinearRgb[i * 3 + 2]
            val clipped = maxOf(cr, cg, cb) > 0.96f
            val w = if (clipped) 0f else weights[i]
            if (w <= 0f) continue
            sumW += w
            sumSR += w * scrLinearRgb[i * 3]
            sumSG += w * scrLinearRgb[i * 3 + 1]
            sumSB += w * scrLinearRgb[i * 3 + 2]
            sumCR += w * cr
            sumCG += w * cg
            sumCB += w * cb
        }

        if (sumW < 4f) {
            val g = priorGain.coerceIn(MIN_PRIOR_GAIN, MAX_PRIOR_GAIN)
            return PhotometricFitResult(g, g, g, 0.01f, 0.01f, 0.01f)
        }

        val invW = 1f / sumW
        val meanSR = sumSR * invW; val meanSG = sumSG * invW; val meanSB = sumSB * invW
        val meanCR = sumCR * invW; val meanCG = sumCG * invW; val meanCB = sumCB * invW

        var varSR = 0f; var varSG = 0f; var varSB = 0f
        var covR = 0f; var covG = 0f; var covB = 0f

        for (i in 0 until n) {
            val cr = camLinearRgb[i * 3]
            val cg = camLinearRgb[i * 3 + 1]
            val cb = camLinearRgb[i * 3 + 2]
            val w = if (maxOf(cr, cg, cb) > 0.96f) 0f else weights[i]
            if (w <= 0f) continue
            val dsr = scrLinearRgb[i * 3] - meanSR
            val dsg = scrLinearRgb[i * 3 + 1] - meanSG
            val dsb = scrLinearRgb[i * 3 + 2] - meanSB
            varSR += w * dsr * dsr
            varSG += w * dsg * dsg
            varSB += w * dsb * dsb
            covR += w * dsr * (cr - meanCR)
            covG += w * dsg * (cg - meanCG)
            covB += w * dsb * (cb - meanCB)
        }

        varSR *= invW; varSG *= invW; varSB *= invW
        covR *= invW; covG *= invW; covB *= invW

        fun solveChannel(cov: Float, variance: Float, meanS: Float, meanC: Float): Float {
            val ratioFallback = (meanC / max(meanS, 0.15f)).coerceIn(MIN_GAIN, MAX_GAIN)
            val fallback = 0.5f * ratioFallback + 0.5f * priorGain.coerceIn(MIN_PRIOR_GAIN, MAX_PRIOR_GAIN)
            val conf = (variance / (variance + EPS_VAR)).coerceIn(0f, 1f)
            val slope = (cov / (variance + 1e-5f)).coerceIn(MIN_GAIN, MAX_GAIN)
            return (fallback * (1f - conf) + slope * conf).coerceIn(MIN_GAIN, MAX_GAIN)
        }

        val aR = solveChannel(covR, varSR, meanSR, meanCR)
        val aG = solveChannel(covG, varSG, meanSG, meanCG)
        val aB = solveChannel(covB, varSB, meanSB, meanCB)

        // Residual is capped per channel, then collapsed to ONE neutral scalar lift (luma) — the composite
        // never adds spatial camera content, so the physical screen cannot ghost through the stream.
        val resR = (meanCR - aR * meanSR).coerceIn(0f, MAX_RESIDUAL)
        val resG = (meanCG - aG * meanSG).coerceIn(0f, MAX_RESIDUAL)
        val resB = (meanCB - aB * meanSB).coerceIn(0f, MAX_RESIDUAL)
        val lift = (0.2126f * resR + 0.7152f * resG + 0.0722f * resB).coerceIn(0f, MAX_BLACK_LIFT)

        return PhotometricFitResult(aR, aG, aB, lift, lift, lift)
    }

    /**
     * Pure mirror of the AUTO branch of `FS_COMPOSITE` for one linear channel (before softClip/gamma):
     * `lit = s * a * vignette + lift * (1 - clamp(s * a * vignette))`. Gain and lift are clamped
     * exactly like the shader. Camera pixels never enter this formula.
     */
    fun compositeLinear(screenLin: Float, gain: Float, blackLift: Float, vignette: Float = 1f): Float {
        val a = gain.coerceIn(MIN_GAIN, MAX_GAIN)
        val lift = blackLift.coerceIn(0f, MAX_BLACK_LIFT)
        val base = screenLin * a * vignette
        return base + lift * (1f - base.coerceIn(0f, 1f))
    }

    /**
     * Computes photographic EV100 from Camera2 CaptureResult hardware exposure metadata.
     */
    fun computeEv100(exposureTimeNs: Long, iso: Int, aperture: Float = 1.8f): Float {
        val tSec = (exposureTimeNs * 1e-9).coerceIn(1e-6, 1.0)
        val effIso = max(25, iso).toDouble()
        val fNum = aperture.toDouble().coerceIn(1.0, 16.0)
        val ev = ln((fNum * fNum / tSec) * (100.0 / effIso)) / ln(2.0)
        return ev.toFloat()
    }

    /**
     * Maps camera EV100 (dark room ~1..4, indoor ~5..8, bright daylight ~11..15) to a smooth
     * prior gain for low-variance screens.
     */
    fun priorGainFromEv100(ev100: Float): Float {
        // EV=3 -> 1.15, EV=8 -> 0.915, EV=13 -> 0.68 (never dims the digital screen below 68%)
        val t = ((ev100 - 3f) / 10f).coerceIn(0f, 1f)
        return (MAX_PRIOR_GAIN - (MAX_PRIOR_GAIN - MIN_PRIOR_GAIN) * t).coerceIn(MIN_PRIOR_GAIN, MAX_PRIOR_GAIN)
    }

    /**
     * Maps Camera2 ISO sensitivity to subtle procedural film/sensor grain amplitude in sRGB [0..0.035].
     */
    fun grainAmountFromIso(iso: Int): Float {
        val clamped = iso.coerceIn(50, 3200).toFloat()
        return (0.004f + 0.026f * ((clamped - 50f) / 3150f)).coerceIn(0.004f, 0.032f)
    }
}
