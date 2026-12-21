package com.screenar.app

import com.screenar.app.tracking.HomographyTracker
import com.screenar.app.tracking.MarkerSpec
import com.screenar.app.tracking.TagDetection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class HomographyTrackerTest {

    private val specs = listOf(
        MarkerSpec(0, 0.01f, 0.02f, 0.06f, 0.09f),
        MarkerSpec(1, 0.94f, 0.02f, 0.99f, 0.09f),
        MarkerSpec(2, 0.94f, 0.91f, 0.99f, 0.98f),
        MarkerSpec(3, 0.01f, 0.91f, 0.06f, 0.98f)
    )

    // True oblique ~50-degree tilted laptop screen quad in camera UV [0..1]^2: TL, TR, BR, BL
    private val trueCamCornersX = doubleArrayOf(0.18, 0.78, 0.88, 0.12)
    private val trueCamCornersY = doubleArrayOf(0.24, 0.16, 0.80, 0.74)

    private fun groundTruthH(): DoubleArray {
        val srcX = doubleArrayOf(0.0, 1.0, 1.0, 0.0)
        val srcY = doubleArrayOf(0.0, 0.0, 1.0, 1.0)
        return HomographyTracker.solveNormalizedDLT(srcX, srcY, trueCamCornersX, trueCamCornersY)!!
    }

    private fun project(h: DoubleArray, x: Double, y: Double): Pair<Float, Float> {
        val z = h[6] * x + h[7] * y + h[8]
        val u = (h[0] * x + h[1] * y + h[2]) / z
        val v = (h[3] * x + h[4] * y + h[5]) / z
        return u.toFloat() to v.toFloat()
    }

    private fun synthTag(h: DoubleArray, spec: MarkerSpec, jitterX: Float = 0f, jitterY: Float = 0f): TagDetection {
        // AprilTag corner order: p[0]=BL(x0,y1), p[1]=BR(x1,y1), p[2]=TR(x1,y0), p[3]=TL(x0,y0)
        val p0 = project(h, spec.x0.toDouble(), spec.y1.toDouble())
        val p1 = project(h, spec.x1.toDouble(), spec.y1.toDouble())
        val p2 = project(h, spec.x1.toDouble(), spec.y0.toDouble())
        val p3 = project(h, spec.x0.toDouble(), spec.y0.toDouble())
        val arr = floatArrayOf(
            p0.first + jitterX, p0.second + jitterY,
            p1.first + jitterX, p1.second + jitterY,
            p2.first + jitterX, p2.second + jitterY,
            p3.first + jitterX, p3.second + jitterY
        )
        return TagDetection(spec.id, arr, 120f)
    }

    @Test
    fun testFourMarkersObliqueRecoveryAndInverse() {
        val h = groundTruthH()
        val tracker = HomographyTracker()
        tracker.updateMarkerSpecs(specs)

        val dets = specs.map { synthTag(h, it) }
        val res = tracker.update(dets, 1.0)
        assertTrue(res.hasQuad)
        assertEquals(4, res.visibleTags)

        for (i in 0 until 4) {
            val err = hypot(
                res.screenCornersUv[i * 2] - trueCamCornersX[i],
                res.screenCornersUv[i * 2 + 1] - trueCamCornersY[i]
            )
            assertTrue("Corner $i error too high: $err", err < 1e-4)
        }

        // Verify column-major invH maps camera center of screen -> screen UV (0.5, 0.5)
        val (cu, cv) = project(h, 0.5, 0.5)
        val m = res.invHColMajor
        val px = m[0] * cu + m[3] * cv + m[6]
        val py = m[1] * cu + m[4] * cv + m[7]
        val pz = m[2] * cu + m[5] * cv + m[8]
        assertTrue("Sign-normalized pz must be > 0", pz > 1e-4f)
        assertEquals(0.5f, px / pz, 1e-3f)
        assertEquals(0.5f, py / pz, 1e-3f)
    }

    @Test
    fun testSingleMarkerOcclusionFallback() {
        val h = groundTruthH()
        val tracker = HomographyTracker()
        tracker.updateMarkerSpecs(specs)

        val dets = listOf(synthTag(h, specs[0]))
        val res = tracker.update(dets, 1.0)
        assertTrue(res.hasQuad)
        assertEquals(1, res.visibleTags)

        for (i in 0 until 4) {
            val err = hypot(
                res.screenCornersUv[i * 2] - trueCamCornersX[i],
                res.screenCornersUv[i * 2 + 1] - trueCamCornersY[i]
            )
            assertTrue("Single-marker corner $i error too high: $err", err < 1e-3)
        }
    }

    @Test
    fun testOutlierMarkerRejection() {
        val h = groundTruthH()
        val tracker = HomographyTracker()
        tracker.updateMarkerSpecs(specs)

        // Corrupt tag 2 by 8% of screen width (e.g. glare reflection)
        val dets = listOf(
            synthTag(h, specs[0]),
            synthTag(h, specs[1]),
            synthTag(h, specs[2], jitterX = 0.08f, jitterY = -0.05f),
            synthTag(h, specs[3])
        )
        val res = tracker.update(dets, 1.0)
        assertTrue(res.hasQuad)
        for (i in 0 until 4) {
            val err = hypot(
                res.screenCornersUv[i * 2] - trueCamCornersX[i],
                res.screenCornersUv[i * 2 + 1] - trueCamCornersY[i]
            )
            assertTrue("Outlier should be rejected; corner $i err=$err", err < 1e-3)
        }
    }
}
