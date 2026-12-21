package com.screenar.app

import com.screenar.app.gl.ArRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Step 4 TDD regression test reproducing Bug #1 from `problem.jpg`:
 * Android SurfaceTexture.getTransformMatrix() already bakes SENSOR_ORIENTATION (90 deg)
 * into camTexMat, so rotating again by camRotDeg=90 produced a 90 deg sideways rotation
 * and an exact (16/9)^2 = 3.1605x aspect-ratio squashing distortion.
 */
class CameraTransformMathTest {

    // Builds standard Android SurfaceTexture.getTransformMatrix() (column-major 4x4)
    // for a rear camera with baked sensor rotation `bakedRotDeg` (0, 90, 180, 270) + FlipV.
    private fun makeAndroidCamTexMat(bakedRotDeg: Int, cropScale: Float = 0.998f): FloatArray {
        val offset = (1f - cropScale) * 0.5f
        val m = FloatArray(16)
        m[10] = 1f
        m[15] = 1f
        when (bakedRotDeg) {
            0 -> {
                // tx = (gx, 1 - gy)
                m[0] = cropScale; m[1] = 0f
                m[4] = 0f;        m[5] = -cropScale
                m[12] = offset;   m[13] = 1f - offset
            }
            90 -> {
                // tx = (1 - gy, 1 - gx)
                m[0] = 0f;         m[1] = -cropScale
                m[4] = -cropScale; m[5] = 0f
                m[12] = 1f - offset; m[13] = 1f - offset
            }
            180 -> {
                // tx = (1 - gx, gy)
                m[0] = -cropScale; m[1] = 0f
                m[4] = 0f;         m[5] = cropScale
                m[12] = 1f - offset; m[13] = offset
            }
            270 -> {
                // tx = (gy, gx)
                m[0] = 0f;        m[1] = cropScale
                m[4] = cropScale; m[5] = 0f
                m[12] = offset;   m[13] = offset
            }
        }
        return m
    }

    // Exact mirror of apriltag_jni.cpp rotateNormCW(su, sv, rotDeg)
    private fun rotateNormCW(su: Float, sv: Float, rotDeg: Int): Pair<Float, Float> = when (((rotDeg % 360) + 360) % 360) {
        90 -> (1f - sv) to su
        180 -> (1f - su) to (1f - sv)
        270 -> sv to (1f - su)
        else -> su to sv
    }

    // Exact mirror of ArRenderer GLSL sampleCamera(uprightUv, extraRotDeg, camTexMat)
    private fun sampleCameraSensorUv(u: Float, v: Float, extraRotDeg: Int, camTexMat: FloatArray): Pair<Float, Float> {
        val (sx, sy) = when (((extraRotDeg % 360) + 360) % 360) {
            90 -> v to (1f - u)
            180 -> (1f - u) to (1f - v)
            270 -> (1f - v) to u
            else -> u to v
        }
        val glX = sx
        val glY = 1f - sy
        val tx = camTexMat[0] * glX + camTexMat[4] * glY + camTexMat[12]
        val ty = camTexMat[1] * glX + camTexMat[5] * glY + camTexMat[13]
        return tx to ty
    }

    @Test
    fun testPortraitWithBakedRot90MatchesAprilTagAndZeroAspectDistortion() {
        val camTexMat = makeAndroidCamTexMat(90, cropScale = 1.0f)
        val camRotDeg = 90
        val sensorW = 1280
        val sensorH = 720
        val targetW = 1080
        val targetH = 2400

        val extraRot = ArRenderer.computeCameraExtraRotationDeg(camRotDeg, camTexMat)
        assertEquals("Baked 90 deg in camTexMat must leave 0 extra rotation in portrait", 0, extraRot)

        // Round-trip lockstep check: AprilTag upright coords -> shader camera sample -> exact raw sensor coords
        val su = 0.23f
        val sv = 0.71f
        val (u, v) = rotateNormCW(su, sv, camRotDeg)
        val (sampledSu, sampledSv) = sampleCameraSensorUv(u, v, extraRot, camTexMat)
        assertEquals(su, sampledSu, 1e-5f)
        assertEquals(sv, sampledSv, 1e-5f)

        // Finite-difference aspect ratio check: must be 1.000x (buggy code was 3.1605x!)
        val (scaleX, scaleY) = ArRenderer.computeCoverUvScale(targetW, targetH, sensorW, sensorH, camRotDeg)
        val eps = 1e-3f
        val (c0x, c0y) = sampleCameraSensorUv(0.5f, 0.5f, extraRot, camTexMat)
        val (dxX, dxY) = sampleCameraSensorUv(0.5f + eps * scaleX, 0.5f, extraRot, camTexMat)
        val (dyX, dyY) = sampleCameraSensorUv(0.5f, 0.5f + eps * scaleY, extraRot, camTexMat)

        val stepDisplayX = kotlin.math.hypot(((dxX - c0x) * sensorW).toDouble(), ((dxY - c0y) * sensorH).toDouble()) / (eps * targetW)
        val stepDisplayY = kotlin.math.hypot(((dyX - c0x) * sensorW).toDouble(), ((dyY - c0y) * sensorH).toDouble()) / (eps * targetH)
        val aspectRatio = stepDisplayX / stepDisplayY
        assertTrue("Aspect distortion ratio must be ~1.0, was $aspectRatio", abs(aspectRatio - 1.0) < 1e-3)
    }

    @Test
    fun testAllDisplayRotationsAndAllBakedCamTexMatsRoundTrip() {
        val rots = intArrayOf(0, 90, 180, 270)
        val viewports = arrayOf(1080 to 2400, 2400 to 1080, 720 to 1280, 1280 to 720)
        for (baked in rots) {
            val camTexMat = makeAndroidCamTexMat(baked, cropScale = 1.0f)
            for (camRot in rots) {
                val extra = ArRenderer.computeCameraExtraRotationDeg(camRot, camTexMat)
                val su = 0.31f
                val sv = 0.64f
                val (u, v) = rotateNormCW(su, sv, camRot)
                val (tx, ty) = sampleCameraSensorUv(u, v, extra, camTexMat)
                assertEquals("baked=$baked camRot=$camRot su mismatch", su, tx, 1e-5f)
                assertEquals("baked=$baked camRot=$camRot sv mismatch", sv, ty, 1e-5f)

                for ((tw, th) in viewports) {
                    val (sx, sy) = ArRenderer.computeCoverUvScale(tw, th, 1280, 720, camRot)
                    val eps = 1e-3f
                    val (c0x, c0y) = sampleCameraSensorUv(0.5f, 0.5f, extra, camTexMat)
                    val (dxX, dxY) = sampleCameraSensorUv(0.5f + eps * sx, 0.5f, extra, camTexMat)
                    val (dyX, dyY) = sampleCameraSensorUv(0.5f, 0.5f + eps * sy, extra, camTexMat)
                    val rx = kotlin.math.hypot(((dxX - c0x) * 1280).toDouble(), ((dxY - c0y) * 720).toDouble()) / (eps * tw)
                    val ry = kotlin.math.hypot(((dyX - c0x) * 1280).toDouble(), ((dyY - c0y) * 720).toDouble()) / (eps * th)
                    assertTrue("Aspect distortion for baked=$baked camRot=$camRot ${tw}x$th: ${rx / ry}", abs(rx / ry - 1.0) < 1e-3)
                }
            }
        }
    }
}
