package com.screenar.app

import com.screenar.app.tracking.LightingEstimator
import com.screenar.app.tracking.TagDetection
import com.screenar.app.tracking.YuvFrameView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.pow

/**
 * TDD regression tests for physical real-time lighting, exposure, glare & white-balance matching
 * using the 4 corner AprilTags (#B8B8B8 light quiet zone + #000000 black border) + outer surround.
 */
class LightingEstimatorTest {

    private val screenCorners = floatArrayOf(0.15f, 0.15f, 0.85f, 0.15f, 0.85f, 0.85f, 0.15f, 0.85f)

    // 4 axis-aligned corner tags in upright [0..1]^2 UV space (BL, BR, TR, TL)
    private val defaultTags = listOf(
        makeTag(0, 0.18f, 0.18f, 0.25f, 0.25f),
        makeTag(1, 0.75f, 0.18f, 0.82f, 0.25f),
        makeTag(2, 0.75f, 0.75f, 0.82f, 0.82f),
        makeTag(3, 0.18f, 0.75f, 0.25f, 0.82f)
    )

    private fun makeTag(id: Int, x0: Float, y0: Float, x1: Float, y1: Float): TagDetection =
        TagDetection(id, floatArrayOf(x0, y1, x1, y1, x1, y0, x0, y0), 120f)

    private fun rgbToYuv(r: Float, g: Float, b: Float): Triple<Byte, Byte, Byte> {
        val y = (0.299f * r + 0.587f * g + 0.114f * b).coerceIn(0f, 1f)
        val u = (-0.168736f * r - 0.331264f * g + 0.5f * b + 0.5f).coerceIn(0f, 1f)
        val v = (0.5f * r - 0.418688f * g - 0.081312f * b + 0.5f).coerceIn(0f, 1f)
        return Triple(
            (y * 255f + 0.5f).toInt().coerceIn(0, 255).toByte(),
            (u * 255f + 0.5f).toInt().coerceIn(0, 255).toByte(),
            (v * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
        )
    }

    // Synthesizes a 320x180 YUV_420_888 frame with padded rowStride and interleaved NV12 UV (pixelStride=2)
    private fun synthYuvFrame(
        surroundRgb: FloatArray,
        blackRgb: FloatArray,
        lightRgb: FloatArray,
        rotationDeg: Int = 0,
        glaredTagId: Int = -1
    ): YuvFrameView {
        val w = 320
        val h = 180
        val yStride = w + 32
        val uvStride = w + 32
        val yBuf = ByteBuffer.allocateDirect(h * yStride)
        val uvInterleaved = ByteBuffer.allocateDirect((h / 2) * uvStride)

        fun uprightRgb(u: Float, v: Float): FloatArray {
            for (tag in defaultTags) {
                val x0 = tag.corners[6]
                val y0 = tag.corners[7]
                val x1 = tag.corners[2]
                val y1 = tag.corners[1]
                val cellX = (x1 - x0) / 7f
                val cellY = (y1 - y0) / 7f
                if (u in (x0 - cellX)..(x1 + cellX) && v in (y0 - cellY)..(y1 + cellY)) {
                    val inBlackBorder = (u in x0..x1 && v in y0..y1)
                    if (tag.id == glaredTagId) {
                        return if (inBlackBorder) floatArrayOf(0.75f, 0.75f, 0.75f) else floatArrayOf(0.99f, 0.99f, 0.99f)
                    }
                    return if (inBlackBorder) blackRgb else lightRgb
                }
            }
            return surroundRgb
        }

        for (sy in 0 until h) {
            val sv = sy.toFloat() / (h - 1)
            for (sx in 0 until w) {
                val su = sx.toFloat() / (w - 1)
                val (u, v) = when (((rotationDeg % 360) + 360) % 360) {
                    90 -> (1f - sv) to su
                    180 -> (1f - su) to (1f - sv)
                    270 -> sv to (1f - su)
                    else -> su to sv
                }
                val rgb = uprightRgb(u, v)
                val (yb, ub, vb) = rgbToYuv(rgb[0], rgb[1], rgb[2])
                yBuf.put(sy * yStride + sx, yb)
                if ((sx and 1) == 0 && (sy and 1) == 0) {
                    val cx = sx ushr 1
                    val cy = sy ushr 1
                    uvInterleaved.put(cy * uvStride + cx * 2, ub)
                    uvInterleaved.put(cy * uvStride + cx * 2 + 1, vb)
                }
            }
        }

        val uSlice = uvInterleaved.duplicate().apply { position(0) }
        val vSlice = uvInterleaved.duplicate().apply { position(1) }
        return YuvFrameView(
            width = w, height = h, rotationDeg = rotationDeg,
            yBuf = yBuf, yOffset = 0, yRowStride = yStride, yPixelStride = 1,
            uBuf = uSlice, uOffset = 0, uRowStride = uvStride, uPixelStride = 2,
            vBuf = vSlice, vOffset = 1, vRowStride = uvStride, vPixelStride = 2
        )
    }

    @Test
    fun testNormalIndoorRoomCalibrationRoundTrip() {
        val est = LightingEstimator()
        val frame = synthYuvFrame(
            surroundRgb = floatArrayOf(0.35f, 0.35f, 0.35f),
            blackRgb = floatArrayOf(0.10f, 0.10f, 0.10f),
            lightRgb = floatArrayOf(0.70f, 0.70f, 0.70f)
        )
        val p = est.estimate(frame, defaultTags, screenCorners)
        assertTrue("Expected gain ~0.92, got ${p.exposureGain}", p.exposureGain in 0.86f..0.98f)
        assertTrue("Expected blackLift ~0.006, got ${p.blackLiftR}", p.blackLiftR in 0.003f..0.011f)
        assertTrue("Expected neutral tint R, got ${p.colorTintR}", p.colorTintR in 0.96f..1.04f)
        assertTrue("Expected neutral tint B, got ${p.colorTintB}", p.colorTintB in 0.96f..1.04f)

        // Forward shader check: #B8B8B8 (0.7216 sRGB) -> ~0.70 sRGB
        val refLin = (184f / 255f).pow(2.2f)
        val predSrgb = (refLin * p.exposureGain * p.colorTintG + p.blackLiftG).pow(1f / 2.2f)
        assertEquals(0.70f, predSrgb, 0.03f)
    }

    @Test
    fun testSunlitGlareRoomLowersGainAndLiftsBlacksAndClampsExtremeGlare() {
        val est = LightingEstimator()
        val frame = synthYuvFrame(
            surroundRgb = floatArrayOf(0.85f, 0.85f, 0.85f),
            blackRgb = floatArrayOf(0.36f, 0.36f, 0.36f),
            lightRgb = floatArrayOf(0.62f, 0.62f, 0.62f)
        )
        val p = est.estimate(frame, defaultTags, screenCorners)
        assertTrue("Sunlit room should lower gain (~0.50), got ${p.exposureGain}", p.exposureGain in 0.42f..0.58f)
        assertTrue("Sunlit glare should lift black floor (~0.106), got ${p.blackLiftG}", p.blackLiftG in 0.08f..0.135f)

        // Extreme glare must still stay legible within clamps
        val estExtreme = LightingEstimator()
        val extreme = synthYuvFrame(
            surroundRgb = floatArrayOf(0.95f, 0.95f, 0.95f),
            blackRgb = floatArrayOf(0.65f, 0.65f, 0.65f),
            lightRgb = floatArrayOf(0.85f, 0.85f, 0.85f)
        )
        val pe = estExtreme.estimate(extreme, defaultTags, screenCorners)
        assertTrue("blackLift must clamp <= 0.14 for text legibility, got ${pe.blackLiftG}", pe.blackLiftG <= 0.141f)
        assertTrue("exposureGain must clamp >= 0.35, got ${pe.exposureGain}", pe.exposureGain >= 0.349f)
    }

    @Test
    fun testWarmTungstenRoomCapturesTintAndPreservesLuminance() {
        val est = LightingEstimator()
        val frame = synthYuvFrame(
            surroundRgb = floatArrayOf(0.42f, 0.36f, 0.28f),
            blackRgb = floatArrayOf(0.14f, 0.10f, 0.06f),
            lightRgb = floatArrayOf(0.76f, 0.69f, 0.59f)
        )
        val p = est.estimate(frame, defaultTags, screenCorners)
        assertTrue("Warm room must boost red tint > 1.06, got ${p.colorTintR}", p.colorTintR > 1.06f)
        assertTrue("Warm room must lower blue tint < 0.88, got ${p.colorTintB}", p.colorTintB < 0.88f)
        assertTrue("R > G > B expected", p.colorTintR > p.colorTintG && p.colorTintG > p.colorTintB)
        val luma = 0.2126f * p.colorTintR + 0.7152f * p.colorTintG + 0.0722f * p.colorTintB
        assertEquals("Tint must preserve luminance = 1.0", 1.0f, luma, 2e-3f)
    }

    @Test
    fun testDarkRoomSaturatedTagFallbackAvoidsChromaArtifact() {
        val est = LightingEstimator()
        val frame = synthYuvFrame(
            surroundRgb = floatArrayOf(0.05f, 0.05f, 0.05f),
            blackRgb = floatArrayOf(0.06f, 0.06f, 0.06f),
            lightRgb = floatArrayOf(0.99f, 0.98f, 0.90f) // clipped channels -> satPeak = 0.99
        )
        val p = est.estimate(frame, defaultTags, screenCorners)
        assertTrue("Dark room fallback gain should be 1.08..1.30, got ${p.exposureGain}", p.exposureGain in 1.08f..1.30f)
        assertTrue("Clipped tag must NOT produce red cast, got ${p.colorTintR}", abs(p.colorTintR - 1f) < 0.04f)
        assertTrue("Clipped tag must NOT produce blue cast, got ${p.colorTintB}", abs(p.colorTintB - 1f) < 0.04f)
        assertTrue("Dark room blackLift should be < 0.01, got ${p.blackLiftR}", p.blackLiftR < 0.01f)
    }

    @Test
    fun testSingleCornerSpecularGlareOutlierRejected() {
        val est = LightingEstimator()
        val frame = synthYuvFrame(
            surroundRgb = floatArrayOf(0.35f, 0.35f, 0.35f),
            blackRgb = floatArrayOf(0.09f, 0.09f, 0.09f),
            lightRgb = floatArrayOf(0.68f, 0.68f, 0.68f),
            glaredTagId = 2
        )
        val p = est.estimate(frame, defaultTags, screenCorners)
        assertTrue("Single-corner specular glare must be rejected (blackLift < 0.015), got ${p.blackLiftR}", p.blackLiftR < 0.015f)
        assertTrue("Exposure gain must stay near 0.87, got ${p.exposureGain}", p.exposureGain in 0.78f..0.96f)
    }

    @Test
    fun testEmaTemporalSmoothingAndCoastFrameHold() {
        val est = LightingEstimator()
        val dark = synthYuvFrame(floatArrayOf(0.05f, 0.05f, 0.05f), floatArrayOf(0.06f, 0.06f, 0.06f), floatArrayOf(0.99f, 0.99f, 0.99f))
        val sunlit = synthYuvFrame(floatArrayOf(0.85f, 0.85f, 0.85f), floatArrayOf(0.36f, 0.36f, 0.36f), floatArrayOf(0.62f, 0.62f, 0.62f))

        val p0 = est.estimate(dark, defaultTags, screenCorners)
        val p1 = est.estimate(sunlit, defaultTags, screenCorners)
        assertTrue("EMA must smooth sudden jump (delta <= 0.08), got ${abs(p1.exposureGain - p0.exposureGain)}", abs(p1.exposureGain - p0.exposureGain) <= 0.08f)

        var last = p1
        repeat(45) { last = est.estimate(sunlit, defaultTags, screenCorners) }
        assertEquals(0.50f, last.exposureGain, 0.05f)

        val coast = est.estimate(sunlit, emptyList(), screenCorners)
        assertEquals("Coast frame must hold previous gain", last.exposureGain, coast.exposureGain, 1e-6f)
    }

    @Test
    fun testAllFourSensorRotationsProduceIdenticalCalibration() {
        val ref = LightingEstimator().estimate(
            synthYuvFrame(floatArrayOf(0.4f, 0.4f, 0.4f), floatArrayOf(0.14f, 0.12f, 0.10f), floatArrayOf(0.72f, 0.68f, 0.62f), rotationDeg = 0),
            defaultTags,
            screenCorners
        )
        for (rot in intArrayOf(90, 180, 270)) {
            val cur = LightingEstimator().estimate(
                synthYuvFrame(floatArrayOf(0.4f, 0.4f, 0.4f), floatArrayOf(0.14f, 0.12f, 0.10f), floatArrayOf(0.72f, 0.68f, 0.62f), rotationDeg = rot),
                defaultTags,
                screenCorners
            )
            assertEquals("rot=$rot gain mismatch", ref.exposureGain, cur.exposureGain, 0.03f)
            assertEquals("rot=$rot blackLift mismatch", ref.blackLiftG, cur.blackLiftG, 0.01f)
            assertEquals("rot=$rot tintR mismatch", ref.colorTintR, cur.colorTintR, 0.03f)
        }
    }
}
