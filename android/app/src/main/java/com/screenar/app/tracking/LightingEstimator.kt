package com.screenar.app.tracking

import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.pow

data class LightingParams(
    val exposureGain: Float = 1.0f,
    val blackLiftR: Float = 0.004f,
    val blackLiftG: Float = 0.004f,
    val blackLiftB: Float = 0.004f,
    val colorTintR: Float = 1.0f,
    val colorTintG: Float = 1.0f,
    val colorTintB: Float = 1.0f
)

class YuvFrameView(
    val width: Int,
    val height: Int,
    val rotationDeg: Int,
    val yBuf: ByteBuffer,
    val yOffset: Int,
    val yRowStride: Int,
    val yPixelStride: Int,
    val uBuf: ByteBuffer,
    val uOffset: Int,
    val uRowStride: Int,
    val uPixelStride: Int,
    val vBuf: ByteBuffer,
    val vOffset: Int,
    val vRowStride: Int,
    val vPixelStride: Int
)

/**
 * Zero-readback, zero-GC real-time physical lighting, exposure, glare & white-balance estimator.
 * Treats the 4 corner AprilTags (`#B8B8B8` quiet zone + `#000000` black border) directly as
 * on-screen optical calibration targets (invariant to dark/light desktop themes), fused with
 * an outer surround ring for smooth handling when `#B8B8B8` clips in dark rooms.
 */
class LightingEstimator(
    private val emaAlpha: Float = 0.08f
) {
    // Pre-allocated scratch buffers (max 4 tags * 16 = 64 samples per set; 16 surround samples)
    private val blkR = FloatArray(64)
    private val blkG = FloatArray(64)
    private val blkB = FloatArray(64)
    private val blkY = FloatArray(64)
    private val blkIdx = IntArray(64)

    private val lgtR = FloatArray(64)
    private val lgtG = FloatArray(64)
    private val lgtB = FloatArray(64)
    private val lgtY = FloatArray(64)
    private val lgtIdx = IntArray(64)

    private val surY = FloatArray(16)
    private val tmpRgb = FloatArray(3)

    private var initialized = false
    private var state = LightingParams()

    fun reset() {
        initialized = false
        state = LightingParams()
    }

    fun estimate(
        frame: YuvFrameView,
        detections: List<TagDetection>,
        screenCornersUv: FloatArray
    ): LightingParams {
        if (detections.isEmpty() || frame.width <= 1 || frame.height <= 1) {
            return state
        }

        val yCap = frame.yBuf.capacity()
        val uCap = frame.uBuf.capacity()
        val vCap = frame.vBuf.capacity()

        var nBlk = 0
        var nLgt = 0
        val tagCount = minOf(detections.size, 4)

        for (ti in 0 until tagCount) {
            val corners = detections[ti].corners
            if (corners.size < 8) continue

            for (s in TAG_T.indices) {
                val t = TAG_T[s]
                // 4 sides of the 7x7 black border (0.5/7 inward)
                if (nBlk < 64 && sampleTagPoint(frame, yCap, uCap, vCap, corners, t, BLACK_IN_LO)) {
                    storeSample(blkR, blkG, blkB, blkY, blkIdx, nBlk++, tmpRgb)
                }
                if (nBlk < 64 && sampleTagPoint(frame, yCap, uCap, vCap, corners, t, BLACK_IN_HI)) {
                    storeSample(blkR, blkG, blkB, blkY, blkIdx, nBlk++, tmpRgb)
                }
                if (nBlk < 64 && sampleTagPoint(frame, yCap, uCap, vCap, corners, BLACK_IN_LO, t)) {
                    storeSample(blkR, blkG, blkB, blkY, blkIdx, nBlk++, tmpRgb)
                }
                if (nBlk < 64 && sampleTagPoint(frame, yCap, uCap, vCap, corners, BLACK_IN_HI, t)) {
                    storeSample(blkR, blkG, blkB, blkY, blkIdx, nBlk++, tmpRgb)
                }

                // 4 sides of the #B8B8B8 outer quiet zone (0.5/7 outward)
                if (nLgt < 64 && sampleTagPoint(frame, yCap, uCap, vCap, corners, t, QUIET_OUT_LO)) {
                    storeSample(lgtR, lgtG, lgtB, lgtY, lgtIdx, nLgt++, tmpRgb)
                }
                if (nLgt < 64 && sampleTagPoint(frame, yCap, uCap, vCap, corners, t, QUIET_OUT_HI)) {
                    storeSample(lgtR, lgtG, lgtB, lgtY, lgtIdx, nLgt++, tmpRgb)
                }
                if (nLgt < 64 && sampleTagPoint(frame, yCap, uCap, vCap, corners, QUIET_OUT_LO, t)) {
                    storeSample(lgtR, lgtG, lgtB, lgtY, lgtIdx, nLgt++, tmpRgb)
                }
                if (nLgt < 64 && sampleTagPoint(frame, yCap, uCap, vCap, corners, QUIET_OUT_HI, t)) {
                    storeSample(lgtR, lgtG, lgtB, lgtY, lgtIdx, nLgt++, tmpRgb)
                }
            }
        }

        if (nBlk < 4 || nLgt < 4) {
            return state
        }

        // Sample 16 outer surround points (0.08 normalized screen UV outside bezel)
        var nSur = 0
        if (screenCornersUv.size >= 8) {
            for (s in SURROUND_T.indices) {
                val t = SURROUND_T[s]
                if (nSur < 16 && sampleQuadPoint(frame, yCap, uCap, vCap, screenCornersUv, t, -0.08f)) {
                    surY[nSur++] = luma709(tmpRgb[0], tmpRgb[1], tmpRgb[2])
                }
                if (nSur < 16 && sampleQuadPoint(frame, yCap, uCap, vCap, screenCornersUv, t, 1.08f)) {
                    surY[nSur++] = luma709(tmpRgb[0], tmpRgb[1], tmpRgb[2])
                }
                if (nSur < 16 && sampleQuadPoint(frame, yCap, uCap, vCap, screenCornersUv, -0.08f, t)) {
                    surY[nSur++] = luma709(tmpRgb[0], tmpRgb[1], tmpRgb[2])
                }
                if (nSur < 16 && sampleQuadPoint(frame, yCap, uCap, vCap, screenCornersUv, 1.08f, t)) {
                    surY[nSur++] = luma709(tmpRgb[0], tmpRgb[1], tmpRgb[2])
                }
            }
        }

        // Robust outlier-resistant trimmed averages (rejects single-corner specular glare & neighbor bleed)
        sortIndicesByKey(blkIdx, blkY, nBlk)
        val blkLo = ((nBlk * 15) / 100).coerceIn(0, nBlk - 1)
        val blkHi = max(blkLo + 1, ((nBlk * 40 + 99) / 100).coerceIn(1, nBlk))
        var bSrgbR = 0f; var bSrgbG = 0f; var bSrgbB = 0f
        for (i in blkLo until blkHi) {
            val k = blkIdx[i]
            bSrgbR += blkR[k]; bSrgbG += blkG[k]; bSrgbB += blkB[k]
        }
        val invBlk = 1f / (blkHi - blkLo)
        bSrgbR *= invBlk; bSrgbG *= invBlk; bSrgbB *= invBlk

        sortIndicesByKey(lgtIdx, lgtY, nLgt)
        val lgtLo = ((nLgt * 25) / 100).coerceIn(0, nLgt - 1)
        val lgtHi = max(lgtLo + 1, ((nLgt * 75 + 99) / 100).coerceIn(1, nLgt))
        var lSrgbR = 0f; var lSrgbG = 0f; var lSrgbB = 0f
        for (i in lgtLo until lgtHi) {
            val k = lgtIdx[i]
            lSrgbR += lgtR[k]; lSrgbG += lgtG[k]; lSrgbB += lgtB[k]
        }
        val invLgt = 1f / (lgtHi - lgtLo)
        lSrgbR *= invLgt; lSrgbG *= invLgt; lSrgbB *= invLgt

        val bLinR = toLinear(bSrgbR); val bLinG = toLinear(bSrgbG); val bLinB = toLinear(bSrgbB)
        val lLinR = toLinear(lSrgbR); val lLinG = toLinear(lSrgbG); val lLinB = toLinear(lSrgbB)

        val bLuma = luma709(bLinR, bLinG, bLinB)
        val lLuma = luma709(lLinR, lLinG, lLinB)
        if (lLuma - bLuma < 0.03f) {
            return state
        }

        // 1. Tag-based linear exposure gain & luminance-preserving white balance
        val dR = max(lLinR - bLinR, 0.01f)
        val dG = max(lLinG - bLinG, 0.01f)
        val dB = max(lLinB - bLinB, 0.01f)
        val dLuma = max(luma709(dR, dG, dB), 1e-4f)

        val gTag = (dLuma / REF_LIGHT_LINEAR).coerceIn(MIN_GAIN, MAX_GAIN)

        val wRawR = dR / dLuma
        val wRawG = dG / dLuma
        val wRawB = dB / dLuma
        val wDampR = (1f + 0.85f * (wRawR - 1f)).coerceIn(0.72f, 1.32f)
        val wDampG = (1f + 0.85f * (wRawG - 1f)).coerceIn(0.72f, 1.32f)
        val wDampB = (1f + 0.85f * (wRawB - 1f)).coerceIn(0.72f, 1.32f)
        val wDampLuma = max(luma709(wDampR, wDampG, wDampB), 1e-4f)
        val wTagR = wDampR / wDampLuma
        val wTagG = wDampG / wDampLuma
        val wTagB = wDampB / wDampLuma

        // 2. Smooth highlight clipping guard + surround fusion for dark rooms
        val satPeak = maxOf(lSrgbR, lSrgbG, lSrgbB)
        val tagConf = ((0.96f - satPeak) / (0.96f - 0.88f)).coerceIn(0f, 1f)
        val surroundLuma = if (nSur >= 3) medianInPlace(surY, nSur) else 0.35f
        val gFallback = (1.22f - 0.75f * surroundLuma).coerceIn(MIN_GAIN, MAX_GAIN)

        val targetGain = lerp(gFallback, gTag, tagConf)
        val targetTintR = lerp(1f, wTagR, tagConf)
        val targetTintG = lerp(1f, wTagG, tagConf)
        val targetTintB = lerp(1f, wTagB, tagConf)

        // 3. Ambient glass glare black-level floor (clamped <= 0.14 linear so text stays crisp)
        val clampedBlackLuma = bLuma.coerceIn(MIN_BLACK_LIN, MAX_BLACK_LIN)
        val targetBlkR: Float
        val targetBlkG: Float
        val targetBlkB: Float
        if (clampedBlackLuma > 0.005f) {
            val scale = clampedBlackLuma / max(bLuma, 1e-5f)
            val loCh = clampedBlackLuma * 0.65f
            val hiCh = clampedBlackLuma * 1.35f
            targetBlkR = (bLinR * scale).coerceIn(loCh, hiCh).coerceIn(MIN_BLACK_LIN, MAX_BLACK_LIN)
            targetBlkG = (bLinG * scale).coerceIn(loCh, hiCh).coerceIn(MIN_BLACK_LIN, MAX_BLACK_LIN)
            targetBlkB = (bLinB * scale).coerceIn(loCh, hiCh).coerceIn(MIN_BLACK_LIN, MAX_BLACK_LIN)
        } else {
            targetBlkR = clampedBlackLuma
            targetBlkG = clampedBlackLuma
            targetBlkB = clampedBlackLuma
        }

        val target = LightingParams(
            exposureGain = targetGain,
            blackLiftR = targetBlkR,
            blackLiftG = targetBlkG,
            blackLiftB = targetBlkB,
            colorTintR = targetTintR,
            colorTintG = targetTintG,
            colorTintB = targetTintB
        )

        state = if (!initialized) {
            initialized = true
            target
        } else {
            LightingParams(
                exposureGain = lerp(state.exposureGain, target.exposureGain, emaAlpha),
                blackLiftR = lerp(state.blackLiftR, target.blackLiftR, emaAlpha),
                blackLiftG = lerp(state.blackLiftG, target.blackLiftG, emaAlpha),
                blackLiftB = lerp(state.blackLiftB, target.blackLiftB, emaAlpha),
                colorTintR = lerp(state.colorTintR, target.colorTintR, emaAlpha),
                colorTintG = lerp(state.colorTintG, target.colorTintG, emaAlpha),
                colorTintB = lerp(state.colorTintB, target.colorTintB, emaAlpha)
            )
        }
        return state
    }

    // Bilinear map from tag-border local (lu, lv) in [0..1]^2 (with p0=BL, p1=BR, p2=TR, p3=TL) -> upright UV
    private fun sampleTagPoint(
        frame: YuvFrameView,
        yCap: Int,
        uCap: Int,
        vCap: Int,
        c: FloatArray,
        lu: Float,
        lv: Float
    ): Boolean {
        val topU = c[6] + lu * (c[4] - c[6])
        val topV = c[7] + lu * (c[5] - c[7])
        val botU = c[0] + lu * (c[2] - c[0])
        val botV = c[1] + lu * (c[3] - c[1])
        val u = topU + lv * (botU - topU)
        val v = topV + lv * (botV - topV)
        return sampleYuvSrgb(frame, yCap, uCap, vCap, u, v, tmpRgb)
    }

    // Bilinear map from screen quad [TL(0,1), TR(2,3), BR(4,5), BL(6,7)] -> upright UV
    private fun sampleQuadPoint(
        frame: YuvFrameView,
        yCap: Int,
        uCap: Int,
        vCap: Int,
        q: FloatArray,
        lu: Float,
        lv: Float
    ): Boolean {
        val topU = q[0] + lu * (q[2] - q[0])
        val topV = q[1] + lu * (q[3] - q[1])
        val botU = q[6] + lu * (q[4] - q[6])
        val botV = q[7] + lu * (q[5] - q[7])
        val u = topU + lv * (botU - topU)
        val v = topV + lv * (botV - topV)
        return sampleYuvSrgb(frame, yCap, uCap, vCap, u, v, tmpRgb)
    }

    private fun sampleYuvSrgb(
        f: YuvFrameView,
        yCap: Int,
        uCap: Int,
        vCap: Int,
        u: Float,
        v: Float,
        outRgb: FloatArray
    ): Boolean {
        val normRot = ((f.rotationDeg % 360) + 360) % 360
        val su: Float
        val sv: Float
        when (normRot) {
            90 -> { su = v; sv = 1f - u }
            180 -> { su = 1f - u; sv = 1f - v }
            270 -> { su = 1f - v; sv = u }
            else -> { su = u; sv = v }
        }
        if (su < 0.002f || su > 0.998f || sv < 0.002f || sv > 0.998f) return false

        val sx = (su * (f.width - 1)).toInt().coerceIn(0, f.width - 1)
        val sy = (sv * (f.height - 1)).toInt().coerceIn(0, f.height - 1)
        val cx = sx ushr 1
        val cy = sy ushr 1

        val yIdx = f.yOffset + sy * f.yRowStride + sx * f.yPixelStride
        val uIdx = f.uOffset + cy * f.uRowStride + cx * f.uPixelStride
        val vIdx = f.vOffset + cy * f.vRowStride + cx * f.vPixelStride
        if (yIdx < 0 || yIdx >= yCap || uIdx < 0 || uIdx >= uCap || vIdx < 0 || vIdx >= vCap) return false

        val y = (f.yBuf.get(yIdx).toInt() and 0xFF) * INV_255
        val cb = ((f.uBuf.get(uIdx).toInt() and 0xFF) - 128) * INV_255
        val cr = ((f.vBuf.get(vIdx).toInt() and 0xFF) - 128) * INV_255

        outRgb[0] = (y + 1.402f * cr).coerceIn(0f, 1f)
        outRgb[1] = (y - 0.344136f * cb - 0.714136f * cr).coerceIn(0f, 1f)
        outRgb[2] = (y + 1.772f * cb).coerceIn(0f, 1f)
        return true
    }

    private fun storeSample(
        rArr: FloatArray, gArr: FloatArray, bArr: FloatArray, yArr: FloatArray, idxArr: IntArray,
        slot: Int, rgb: FloatArray
    ) {
        rArr[slot] = rgb[0]
        gArr[slot] = rgb[1]
        bArr[slot] = rgb[2]
        yArr[slot] = luma709(rgb[0], rgb[1], rgb[2])
        idxArr[slot] = slot
    }

    // Insertion sort on tiny (<=64) index arrays: zero allocations, ~1us
    private fun sortIndicesByKey(indices: IntArray, keys: FloatArray, count: Int) {
        for (i in 1 until count) {
            val idx = indices[i]
            val key = keys[idx]
            var j = i - 1
            while (j >= 0 && keys[indices[j]] > key) {
                indices[j + 1] = indices[j]
                j--
            }
            indices[j + 1] = idx
        }
    }

    private fun medianInPlace(arr: FloatArray, count: Int): Float {
        for (i in 1 until count) {
            val v = arr[i]
            var j = i - 1
            while (j >= 0 && arr[j] > v) {
                arr[j + 1] = arr[j]
                j--
            }
            arr[j + 1] = v
        }
        return arr[count ushr 1]
    }

    private fun toLinear(srgb: Float): Float = srgb.coerceIn(0f, 1f).pow(2.2f)
    private fun luma709(r: Float, g: Float, b: Float): Float = 0.2126f * r + 0.7152f * g + 0.0722f * b
    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    companion object {
        private const val INV_255 = 1f / 255f
        // Known #B8B8B8 quiet-zone linear luminance: (184 / 255)^2.2
        private val REF_LIGHT_LINEAR = (184f / 255f).pow(2.2f)
        private const val MIN_GAIN = 0.35f
        private const val MAX_GAIN = 1.30f
        private const val MIN_BLACK_LIN = 0.001f
        private const val MAX_BLACK_LIN = 0.14f

        private val TAG_T = floatArrayOf(1.5f / 7f, 2.5f / 7f, 4.5f / 7f, 5.5f / 7f)
        private const val BLACK_IN_LO = 0.5f / 7f
        private const val BLACK_IN_HI = 6.5f / 7f
        private const val QUIET_OUT_LO = -0.5f / 7f
        private const val QUIET_OUT_HI = 7.5f / 7f

        private val SURROUND_T = floatArrayOf(0.2f, 0.4f, 0.6f, 0.8f)
    }
}
