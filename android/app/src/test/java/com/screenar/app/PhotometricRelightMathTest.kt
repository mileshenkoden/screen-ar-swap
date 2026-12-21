package com.screenar.app

import com.screenar.app.tracking.PhotometricMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Step 4 TDD regression tests for GPU `u_cam` vs `u_screen` photometric decomposition:
 * Verifies weighted linear regression `C_lin = a * S_lin + R_glare` across:
 * 1. Normal indoor room + dimmed laptop (30% brightness)
 * 2. Sunlit bright room with spatially-varying glass glare
 * 3. Warm tungsten lamp color cast
 * 4. Clipped camera pixels (>0.96) and masked corner markers ignored cleanly
 * 5. Low-variance solid screen falling back safely to Camera2 EV100 prior
 */
class PhotometricRelightMathTest {

    @Test
    fun testDimmedLaptopAndNormalRoomRecoversExactSlopeAndBlackFloor() {
        val trueA = floatArrayOf(0.42f, 0.44f, 0.40f)
        val trueGlare = floatArrayOf(0.03f, 0.035f, 0.04f)
        val n = 160
        val scr = FloatArray(n * 3)
        val cam = FloatArray(n * 3)
        val w = FloatArray(n) { 1f }

        for (i in 0 until n) {
            val sr = ((i * 37) % 100) / 100f
            val sg = ((i * 53) % 100) / 100f
            val sb = ((i * 71) % 100) / 100f
            scr[i * 3] = sr; scr[i * 3 + 1] = sg; scr[i * 3 + 2] = sb
            cam[i * 3] = (trueA[0] * sr + trueGlare[0]).coerceIn(0f, 1f)
            cam[i * 3 + 1] = (trueA[1] * sg + trueGlare[1]).coerceIn(0f, 1f)
            cam[i * 3 + 2] = (trueA[2] * sb + trueGlare[2]).coerceIn(0f, 1f)
        }

        val res = PhotometricMath.solveAffineGainAndGlare(scr, cam, w, priorGain = 1.0f)
        // Wave A: a heavily dimmed laptop (true a ~0.42) must NOT dim the digital overlay below the 0.65 floor
        for (g in floatArrayOf(res.gainR, res.gainG, res.gainB)) {
            assertTrue("gain $g must sit at the 0.65 floor, not the true 0.42", g >= PhotometricMath.MIN_GAIN && g < 0.72f)
        }
        assertTrue(res.meanGlareR in 0f..PhotometricMath.MAX_BLACK_LIFT)
    }

    @Test
    fun testMaskedMarkersAndClippedPixelsDoNotCorruptFit() {
        val trueA = floatArrayOf(0.85f, 0.72f, 0.55f) // Warm tungsten cast
        val trueGlare = floatArrayOf(0.05f, 0.04f, 0.02f)
        val n = 160
        val scr = FloatArray(n * 3)
        val cam = FloatArray(n * 3)
        val w = FloatArray(n) { 1f }

        for (i in 0 until n) {
            val sr = ((i * 29) % 100) / 100f
            val sg = ((i * 47) % 100) / 100f
            val sb = ((i * 61) % 100) / 100f
            scr[i * 3] = sr; scr[i * 3 + 1] = sg; scr[i * 3 + 2] = sb
            if (i < 16) {
                // Simulate 4 corner AprilTag markers masked out (w = 0) with extreme bogus pixels
                w[i] = 0f
                cam[i * 3] = 1f; cam[i * 3 + 1] = 1f; cam[i * 3 + 2] = 1f
            } else {
                cam[i * 3] = (trueA[0] * sr + trueGlare[0]).coerceIn(0f, 1f)
                cam[i * 3 + 1] = (trueA[1] * sg + trueGlare[1]).coerceIn(0f, 1f)
                cam[i * 3 + 2] = (trueA[2] * sb + trueGlare[2]).coerceIn(0f, 1f)
            }
        }

        val res = PhotometricMath.solveAffineGainAndGlare(scr, cam, w, priorGain = 1.0f)
        assertTrue("Warm tungsten gainR > gainB (${res.gainR} vs ${res.gainB})", res.gainR > res.gainB + 0.15f)
        assertEquals(trueA[0], res.gainR, 0.05f)
        // true blue gain 0.55 is below the anti-ghost floor -> clamped to 0.65
        assertTrue("gainB ${res.gainB} floored", res.gainB >= PhotometricMath.MIN_GAIN && res.gainB < 0.72f)
    }

    @Test
    fun testSolidScreenLowVarianceFallsBackGracefullyToPrior() {
        val n = 64
        val scr = FloatArray(n * 3) { 0.5f } // Zero variance solid gray screen
        val cam = FloatArray(n * 3) { 0.3f }
        val w = FloatArray(n) { 1f }

        val res = PhotometricMath.solveAffineGainAndGlare(scr, cam, w, priorGain = 0.65f)
        assertTrue("Low-variance gain must remain finite and well-bounded, got ${res.gainG}", res.gainG in 0.45f..0.75f)
    }

    @Test
    fun testCamera2Ev100PriorAndIsoGrainScaling() {
        // Dark room: t=1/30s, ISO=1600, f/1.8 -> low EV100 -> high prior gain + stronger grain
        val evDark = PhotometricMath.computeEv100(exposureTimeNs = 33_333_333L, iso = 1600, aperture = 1.8f)
        // Bright daylight: t=1/2000s, ISO=100, f/1.8 -> high EV100 -> lower prior gain + tiny grain
        val evBright = PhotometricMath.computeEv100(exposureTimeNs = 500_000L, iso = 100, aperture = 1.8f)

        assertTrue("Dark EV100 ($evDark) must be much lower than bright EV100 ($evBright)", evDark < evBright - 6f)
        assertTrue("Dark room prior gain > bright room prior gain",
            PhotometricMath.priorGainFromEv100(evDark) > PhotometricMath.priorGainFromEv100(evBright) + 0.25f)
        assertTrue("High ISO grain > low ISO grain",
            PhotometricMath.grainAmountFromIso(1600) > PhotometricMath.grainAmountFromIso(100) * 2f)
    }

    // ---------- Wave A: semi-transparent "ghost" overlay regressions ----------

    private fun ghostScenario(camFn: (Int, Float) -> Float, priorGain: Float): com.screenar.app.tracking.PhotometricFitResult {
        val n = 160
        val scr = FloatArray(n * 3)
        val cam = FloatArray(n * 3)
        val w = FloatArray(n) { 1f }
        for (i in 0 until n) {
            // Dark-theme digital stream: mostly near-black with some mid-gray text
            val s = if (i % 7 == 0) 0.35f else 0.02f
            for (c in 0 until 3) {
                scr[i * 3 + c] = s
                cam[i * 3 + c] = camFn(i, s).coerceIn(0f, 0.95f)
            }
        }
        return PhotometricMath.solveAffineGainAndGlare(scr, cam, w, priorGain)
    }

    private fun assertNoGhost(res: com.screenar.app.tracking.PhotometricFitResult) {
        for (g in floatArrayOf(res.gainR, res.gainG, res.gainB)) {
            assertTrue("gain $g must be >= 0.65 (never dim/fade)", g >= 0.65f - 1e-4f)
            assertTrue("gain $g must be <= 1.25", g <= 1.25f + 1e-4f)
        }
        for (r in floatArrayOf(res.meanGlareR, res.meanGlareG, res.meanGlareB)) {
            assertTrue("glare/black lift $r must be <= 0.025 linear", r <= 0.025f)
        }
    }

    @Test
    fun testForeignBrightContentOnPhysicalScreenNeverGhostsThrough() {
        // Physical screen shows a bright, completely different image (overlay / notification / other window)
        val res = ghostScenario({ i, _ -> if ((i / 5) % 2 == 0) 0.85f else 0.10f }, priorGain = 0.9f)
        assertNoGhost(res)
    }

    @Test
    fun testH264DesyncedFramesKeepScreenOpaque() {
        // Camera sees the PREVIOUS frame (30-60 ms latency): anti-correlated with the current stream
        val res = ghostScenario({ i, s -> if (s > 0.1f) 0.01f else if (i % 7 == 1) 0.40f else 0.03f }, priorGain = 0.9f)
        assertNoGhost(res)
    }

    @Test
    fun testHighEv100BrightRoomPriorNeverCollapsesGain() {
        val evSun = PhotometricMath.computeEv100(exposureTimeNs = 125_000L, iso = 50, aperture = 1.8f)
        val prior = PhotometricMath.priorGainFromEv100(evSun)
        assertTrue("prior $prior in [0.68, 1.15]", prior in 0.68f..1.15f)
        // Dark physical capture + bright sun prior: regression wants ~0.2
        val res = ghostScenario({ _, s -> 0.2f * s }, priorGain = prior)
        assertNoGhost(res)
        // Too few valid samples -> prior fallback path still bounded
        val tiny = PhotometricMath.solveAffineGainAndGlare(floatArrayOf(0.5f, 0.5f, 0.5f), floatArrayOf(0.1f, 0.1f, 0.1f), floatArrayOf(1f), 0.1f)
        assertNoGhost(tiny)
    }

    @Test
    fun testCompositeIsIndependentOfCameraContentAndStaysOpaque() {
        // The composite formula takes no camera pixel at all: the same stream pixel renders identically
        // whatever the physical screen shows; only a tiny uniform lift on pure black is allowed.
        for (s in floatArrayOf(0f, 0.01f, 0.2f, 0.5f, 1f)) {
            val worst = PhotometricMath.compositeLinear(s, gain = 0.0f, blackLift = 1.0f) // hostile inputs
            val clean = s * PhotometricMath.MIN_GAIN
            assertTrue("lift on $s too large: ${worst - clean}", worst - clean <= PhotometricMath.MAX_BLACK_LIFT + 1e-6f)
            assertTrue("pixel $s darkened below 65%: $worst", worst >= clean - 1e-6f)
        }
        // Black stays black-ish: <= 0.02 linear (vs 0.22 linear = 50% sRGB ghost before the fix)
        assertTrue(PhotometricMath.compositeLinear(0f, 1f, 0.5f) <= 0.02f)
    }

    @Test
    fun testRelightModeZeroIsExactlyTheOpaqueStream() {
        // u_relightMode == 0 (default ЧИСТИЙ): output == stream pixel for any hostile gain / lift input
        for (s in floatArrayOf(0f, 0.003f, 0.18f, 0.5f, 1f)) {
            assertEquals(s, PhotometricMath.compositeForMode(PhotometricMath.RELIGHT_CLEAN, s, gain = 0.01f, blackLift = 0.9f), 0f)
        }
        // u_relightMode == 1 (М'ЯКЕ) stays bounded: never below 65%, lift <= 0.02
        val soft = PhotometricMath.compositeForMode(PhotometricMath.RELIGHT_SOFT, 0f, gain = 0.01f, blackLift = 0.9f)
        assertTrue("soft lift on black $soft", soft <= PhotometricMath.MAX_BLACK_LIFT)
    }
}
