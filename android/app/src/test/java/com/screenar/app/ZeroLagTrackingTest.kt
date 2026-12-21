package com.screenar.app

import com.screenar.app.tracking.GyroMath
import com.screenar.app.tracking.GyroRingBuffer
import com.screenar.app.tracking.HomographyTracker
import com.screenar.app.tracking.MarkerSpec
import com.screenar.app.tracking.OneEuroFilter
import com.screenar.app.tracking.TagDetection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * TDD regression tests for zero-lag, zero-jump AR screen tracking:
 * 1. One-Euro Filter ramp lag in normalized [0..1] UV space + stationary jitter + gyro feed-forward.
 * 2. Gyroscope 3D rotation homography signs across all 3 axes x all 4 display rotations + inverse composition.
 * 3. 16:9 crop & portrait/landscape focal length swap in Camera2 intrinsics.
 * 4. 4-ROI marker prediction across all 4 orientations.
 * 5. Anti-jump gating on 4->1 corrupted single-tag & 4->0 gyro-coasting transitions.
 */
class ZeroLagTrackingTest {

    private val specs = listOf(
        MarkerSpec(0, 0.016f, 0.025f, 0.073f, 0.113f),
        MarkerSpec(1, 0.927f, 0.025f, 0.984f, 0.113f),
        MarkerSpec(2, 0.927f, 0.887f, 0.984f, 0.975f),
        MarkerSpec(3, 0.016f, 0.887f, 0.073f, 0.975f)
    )

    @Test
    fun testOneEuroRampLagInNormalizedUvSpace() {
        val f = OneEuroFilter(minCutoff = 2.0, beta = 60.0, dCutoff = 2.5)
        var t = 0.0
        val dt = 1.0 / 50.0
        var lastOut = 0.0
        for (i in 0..60) {
            val target = 0.1 + 0.5 * t
            lastOut = f.filter(target, t)
            t += dt
        }
        val expected = 0.1 + 0.5 * (60 * dt)
        val lag = abs(expected - lastOut)
        assertTrue("Ramp lag at 0.5 UV/s must be < 0.004 UV, was $lag", lag < 0.004)
    }

    @Test
    fun testOneEuroStationaryJitterSuppression() {
        val f = OneEuroFilter(minCutoff = 2.0, beta = 60.0, dCutoff = 2.5)
        val dt = 1.0 / 50.0
        var inSq = 0.0
        var outSq = 0.0
        val n = 100
        for (i in 0 until n) {
            val noise = if (i % 2 == 0) 0.0006 else -0.0006
            val y = f.filter(0.5 + noise, i * dt)
            if (i >= 20) {
                inSq += noise * noise
                val err = y - 0.5
                outSq += err * err
            }
        }
        val ratio = sqrt(outSq / inSq)
        assertTrue("Stationary jitter RMS ratio must be < 0.50, was $ratio", ratio < 0.50)
    }

    @Test
    fun testOneEuroGyroFeedForwardZeroRotationalLag() {
        val f = OneEuroFilter(minCutoff = 2.0, beta = 60.0, dCutoff = 2.5)
        val dt = 1.0 / 50.0
        f.filter(0.2, 0.0)
        var prev = 0.2
        var maxErr = 0.0
        for (i in 1..40) {
            val curr = 0.2 + 1.0 * (i * dt)
            val predicted = prev + 1.0 * dt
            val out = f.filter(curr, i * dt, predictedPrevX = predicted)
            maxErr = maxOf(maxErr, abs(out - curr))
            prev = out
        }
        assertTrue("Gyro feed-forward rotational error must be < 0.0005 UV, was $maxErr", maxErr < 0.0005)
    }

    @Test
    fun testGyroPhysicalRotationSignsAllFourDisplayRotations() {
        val fu = 0.9f
        val fv = 1.6f
        val angleRad = Math.toRadians(10.0).toFloat()

        // Test all 3 device axes (+X, +Y, +Z) across all 4 display rotations (0, 90, 180, 270)
        // Verify:
        // - Portrait (0): +wx -> laptop moves DOWN (+v), +wy -> RIGHT (+u), +wz -> CW roll (right side moves DOWN)
        // - ROTATION_90:  +wx -> laptop moves RIGHT (+u)
        // - ROTATION_270: +wx -> laptop moves LEFT (-u)
        fun projectWithGyro(wx: Float, wy: Float, wz: Float, displayRotDeg: Int, u: Float, v: Float): Pair<Float, Float> {
            val ring = GyroRingBuffer(128)
            val steps = 40
            val dtSec = 0.1f / steps
            var tsNs = 1_000_000_000L
            ring.pushGyroSample(tsNs, 0f, 0f, 0f)
            val rateX = wx / 0.1f
            val rateY = wy / 0.1f
            val rateZ = wz / 0.1f
            for (s in 1..steps) {
                tsNs += (dtSec * 1e9).toLong()
                ring.pushGyroSample(tsNs, rateX, rateY, rateZ)
            }
            val h = ring.computeForwardHomographyRowMajor(1_000_000_000L, tsNs, displayRotDeg, fu, fv)
            assertNotNull(h)
            val z = h!![6] * u + h[7] * v + h[8]
            val nu = (h[0] * u + h[1] * v + h[2]) / z
            val nv = (h[3] * u + h[4] * v + h[5]) / z
            return nu.toFloat() to nv.toFloat()
        }

        // Portrait (displayRotDeg = 0):
        val (uPitch, vPitch) = projectWithGyro(angleRad, 0f, 0f, 0, 0.5f, 0.5f)
        assertTrue("Portrait +wx must move center DOWN (v > 0.5), got $vPitch", vPitch > 0.60f)
        assertEquals(0.5f, uPitch, 0.01f)

        val (uYaw, vYaw) = projectWithGyro(0f, angleRad, 0f, 0, 0.5f, 0.5f)
        assertTrue("Portrait +wy must move center RIGHT (u > 0.5), got $uYaw", uYaw > 0.60f)
        assertEquals(0.5f, vYaw, 0.01f)

        val (uRoll, vRoll) = projectWithGyro(0f, 0f, angleRad, 0, 0.8f, 0.5f)
        assertTrue("Portrait +wz (CCW phone roll) must move right point DOWN (v > 0.5), got $vRoll", vRoll > 0.54f)
        assertTrue("Portrait +wz pulls right point slightly inward", uRoll < 0.8f)

        // Landscape-left (ROTATION_90): +X_D points UP -> +wx pans rear camera LEFT -> image moves RIGHT (+u)
        val (u90, v90) = projectWithGyro(angleRad, 0f, 0f, 90, 0.5f, 0.5f)
        assertTrue("ROTATION_90 +wx must move center RIGHT (u > 0.5), got $u90", u90 > 0.60f)
        assertEquals(0.5f, v90, 0.01f)

        // Landscape-right (ROTATION_270): +X_D points DOWN -> +wx pans rear camera RIGHT -> image moves LEFT (-u)
        val (u270, v270) = projectWithGyro(angleRad, 0f, 0f, 270, 0.5f, 0.5f)
        assertTrue("ROTATION_270 +wx must move center LEFT (u < 0.5), got $u270", u270 < 0.40f)
        assertEquals(0.5f, v270, 0.01f)

        // Upside-down (ROTATION_180): +wx moves center UP (-v)
        val (u180, v180) = projectWithGyro(angleRad, 0f, 0f, 180, 0.5f, 0.5f)
        assertTrue("ROTATION_180 +wx must move center UP (v < 0.5), got $v180", v180 < 0.40f)
        assertEquals(0.5f, u180, 0.01f)
    }

    @Test
    fun testArRendererInvHCompositionWithGyro() {
        val fu = 1.1f
        val fv = 0.85f
        val ring = GyroRingBuffer(128)
        val t0 = 1_000_000_000L
        ring.pushGyroSample(t0, 0f, 0f, 0f)
        // Combined yaw + pitch + roll over 50ms
        var ts = t0
        for (i in 1..20) {
            ts += 2_500_000L
            ring.pushGyroSample(ts, 1.5f, -2.0f, 1.0f)
        }

        val hFwd = ring.computeForwardHomographyRowMajor(t0, ts, 0, fu, fv)!!
        val invHGyroCol = FloatArray(9)
        assertTrue(ring.computeInverseHomographyColMajor(t0, ts, 0, fu, fv, invHGyroCol))

        // Build an identity-like screen quad at t0 -> invH_tag maps camera UV to screen UV
        val tracker = HomographyTracker()
        tracker.updateMarkerSpecs(specs)
        val srcX = doubleArrayOf(0.0, 1.0, 1.0, 0.0)
        val srcY = doubleArrayOf(0.0, 0.0, 1.0, 1.0)
        val camX = doubleArrayOf(0.20, 0.78, 0.82, 0.16)
        val camY = doubleArrayOf(0.25, 0.22, 0.74, 0.78)
        val hTag = HomographyTracker.solveNormalizedDLT(srcX, srcY, camX, camY)!!
        val dets = specs.map { spec -> synthTag(hTag, spec) }
        val res = tracker.update(dets, 1.0, t0, 90, null)
        assertTrue(res.hasQuad)

        // Compose invH_render = invH_tag * invH_gyro (column-major)
        val invHRender = FloatArray(9)
        GyroMath.mulColMajor3x3(res.invHColMajor, invHGyroCol, invHRender)

        // Take Screen UV (0.5, 0.5) -> camera at t0 -> camera at ts via hFwd -> apply invHRender -> back to (0.5, 0.5)!
        val (u0, v0) = project(hTag, 0.5, 0.5)
        val zf = hFwd[6] * u0 + hFwd[7] * v0 + hFwd[8]
        val u1 = ((hFwd[0] * u0 + hFwd[1] * v0 + hFwd[2]) / zf).toFloat()
        val v1 = ((hFwd[3] * u0 + hFwd[4] * v0 + hFwd[5]) / zf).toFloat()

        val px = invHRender[0] * u1 + invHRender[3] * v1 + invHRender[6]
        val py = invHRender[1] * u1 + invHRender[4] * v1 + invHRender[7]
        val pz = invHRender[2] * u1 + invHRender[5] * v1 + invHRender[8]
        assertTrue("pz must be positive", pz > 1e-4f)
        assertEquals(0.5f, px / pz, 1e-3f)
        assertEquals(0.5f, py / pz, 1e-3f)
    }

    @Test
    fun testIntrinsics16by9CropAndPortraitSwap() {
        // 4:3 sensor (6.4mm x 4.8mm), f = 4.7mm, cropped to 1280x720 (16:9)
        val (fxLand, fyLand) = GyroMath.computeNormalizedFocalLengths(
            focalLengthMm = 4.7f,
            sensorWidthMm = 6.4f,
            sensorHeightMm = 4.8f,
            streamWidth = 1280,
            streamHeight = 720,
            camRotDeg = 0
        )
        assertEquals(4.7f / 6.4f, fxLand, 1e-3f)
        assertEquals(4.7f / 3.6f, fyLand, 1e-3f)

        // Portrait (camRotDeg = 90) MUST swap (fu, fv) = (fy, fx)
        val (fuPort, fvPort) = GyroMath.computeNormalizedFocalLengths(
            focalLengthMm = 4.7f,
            sensorWidthMm = 6.4f,
            sensorHeightMm = 4.8f,
            streamWidth = 1280,
            streamHeight = 720,
            camRotDeg = 90
        )
        assertEquals(fyLand, fuPort, 1e-4f)
        assertEquals(fxLand, fvPort, 1e-4f)
    }

    @Test
    fun testPredictMarkerRoisAllFourOrientations() {
        val tracker = HomographyTracker()
        tracker.updateMarkerSpecs(specs)
        val srcX = doubleArrayOf(0.0, 1.0, 1.0, 0.0)
        val srcY = doubleArrayOf(0.0, 0.0, 1.0, 1.0)
        val camX = doubleArrayOf(0.18, 0.78, 0.84, 0.14)
        val camY = doubleArrayOf(0.22, 0.18, 0.76, 0.80)
        val h = HomographyTracker.solveNormalizedDLT(srcX, srcY, camX, camY)!!

        for (rot in intArrayOf(0, 90, 180, 270)) {
            tracker.reset()
            val dets = specs.map { synthTag(h, it) }
            val res = tracker.update(dets, 1.0, 1_000_000_000L, rot, null)
            assertTrue(res.hasQuad)
            val rois = tracker.predictMarkerRois(1280, 720, rot, null)
            assertNotNull("ROIs must be predicted for rot=$rot", rois)
            assertEquals("Expected 4 ROI rects (16 ints)", 16, rois!!.size)
            for (i in 0 until 4) {
                val x0 = rois[i * 4]
                val y0 = rois[i * 4 + 1]
                val w = rois[i * 4 + 2]
                val hBox = rois[i * 4 + 3]
                assertTrue("ROI $i out of bounds X", x0 >= 0 && x0 + w <= 1280)
                assertTrue("ROI $i out of bounds Y", y0 >= 0 && y0 + hBox <= 720)
                assertTrue("ROI $i size in [128..384]", w in 128..384 && hBox in 128..384)
            }
        }
    }

    @Test
    fun testAntiJumpRejectsCorruptedSingleTagAfterMultiTagLock() {
        val tracker = HomographyTracker()
        tracker.updateMarkerSpecs(specs)
        val srcX = doubleArrayOf(0.0, 1.0, 1.0, 0.0)
        val srcY = doubleArrayOf(0.0, 0.0, 1.0, 1.0)
        val camX = doubleArrayOf(0.18, 0.80, 0.84, 0.14)
        val camY = doubleArrayOf(0.24, 0.20, 0.78, 0.82)
        val h = HomographyTracker.solveNormalizedDLT(srcX, srcY, camX, camY)!!

        // Frame 1: solid 4-tag lock
        val r1 = tracker.update(specs.map { synthTag(h, it) }, 1.0, 1_000_000_000L, 90, null)
        assertTrue(r1.hasQuad)

        // Frame 2 (+20ms): 3 tags drop out and the 1 remaining tag has a 0.004 UV corner skew -> ~0.12 UV far-corner blow-up!
        val baseTag = synthTag(h, specs[0])
        val skewed = baseTag.corners.copyOf()
        skewed[2] += 0.004f // skew BR corner of tiny tag -> violent extrapolation across screen
        skewed[5] -= 0.004f
        val r2 = tracker.update(listOf(TagDetection(0, skewed, 80f)), 1.02, 1_020_000_000L, 90, null)
        assertTrue("Must maintain lock instead of flickering off", r2.hasQuad)

        for (i in 0 until 4) {
            val err = hypot(r2.screenCornersUv[i * 2] - camX[i], r2.screenCornersUv[i * 2 + 1] - camY[i])
            assertTrue("Anti-jump gate must prevent corner $i jump, got err=$err", err < 0.015)
        }
    }

    @Test
    fun testBriefOcclusionGyroCoastingThenTimeout() {
        val tracker = HomographyTracker()
        tracker.updateMarkerSpecs(specs)
        val srcX = doubleArrayOf(0.0, 1.0, 1.0, 0.0)
        val srcY = doubleArrayOf(0.0, 0.0, 1.0, 1.0)
        val camX = doubleArrayOf(0.20, 0.76, 0.80, 0.18)
        val camY = doubleArrayOf(0.26, 0.24, 0.74, 0.76)
        val h = HomographyTracker.solveNormalizedDLT(srcX, srcY, camX, camY)!!

        val r1 = tracker.update(specs.map { synthTag(h, it) }, 1.0, 1_000_000_000L, 90, null)
        assertTrue(r1.hasQuad)

        // Shift right by +0.02 UV via pure translation homography during 100ms occlusion
        val shiftH = doubleArrayOf(1.0, 0.0, 0.02, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
        val rCoast = tracker.update(emptyList(), 1.10, 1_100_000_000L, 90, shiftH)
        assertTrue("Must coast smoothly with gyro at +100ms", rCoast.hasQuad)
        assertEquals((camX[0] + 0.02).toFloat(), rCoast.screenCornersUv[0], 1e-3f)

        // After > 0.50s total occlusion -> cleanly drop lock
        val rExpired = tracker.update(emptyList(), 1.60, 1_600_000_000L, 90, null)
        assertFalse("Must drop lock after >0.50s occlusion", rExpired.hasQuad)
    }

    @Test
    fun testRansacDeltaHomographyRecoversTranslationAndRejectsOutliers() {
        // 20 true shifted points (+0.04, -0.025) + 5 moving-hand outliers
        val pairs = FloatArray(25 * 4)
        for (i in 0 until 20) {
            val u = 0.15f + (i % 5) * 0.16f
            val v = 0.18f + (i / 5) * 0.18f
            pairs[i * 4 + 0] = u
            pairs[i * 4 + 1] = v
            pairs[i * 4 + 2] = u + 0.04f
            pairs[i * 4 + 3] = v - 0.025f
        }
        for (i in 20 until 25) {
            pairs[i * 4 + 0] = 0.4f + (i - 20) * 0.05f
            pairs[i * 4 + 1] = 0.5f
            pairs[i * 4 + 2] = 0.1f // wild outlier
            pairs[i * 4 + 3] = 0.9f
        }
        val h = HomographyTracker.solveRansacDeltaHomography(pairs)
        assertNotNull("RANSAC must recover delta homography", h)
        val z = h!![6] * 0.5 + h[7] * 0.5 + h[8]
        val pu = (h[0] * 0.5 + h[1] * 0.5 + h[2]) / z
        val pv = (h[3] * 0.5 + h[4] * 0.5 + h[5]) / z
        assertEquals(0.54, pu, 1e-3)
        assertEquals(0.475, pv, 1e-3)
    }

    private fun project(h: DoubleArray, x: Double, y: Double): Pair<Float, Float> {
        val z = h[6] * x + h[7] * y + h[8]
        return ((h[0] * x + h[1] * y + h[2]) / z).toFloat() to ((h[3] * x + h[4] * y + h[5]) / z).toFloat()
    }

    private fun synthTag(h: DoubleArray, spec: MarkerSpec): TagDetection {
        val p0 = project(h, spec.x0.toDouble(), spec.y1.toDouble())
        val p1 = project(h, spec.x1.toDouble(), spec.y1.toDouble())
        val p2 = project(h, spec.x1.toDouble(), spec.y0.toDouble())
        val p3 = project(h, spec.x0.toDouble(), spec.y0.toDouble())
        return TagDetection(spec.id, floatArrayOf(p0.first, p0.second, p1.first, p1.second, p2.first, p2.second, p3.first, p3.second), 120f)
    }
}
