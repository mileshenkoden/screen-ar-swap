package com.screenar.app.tracking

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class TrackingResult(
    val hasQuad: Boolean,
    val visibleTags: Int,
    // Column-major 3x3 inverse homography mapping upright Camera UV [0..1]^2 -> Screen UV [0..1]^2
    val invHColMajor: FloatArray,
    // Smoothed 4 screen corners in upright Camera UV [0..1]^2: TL, TR, BR, BL (8 floats)
    val screenCornersUv: FloatArray,
    // Camera frame timestamp (ns) for which invHColMajor is exact
    val anchorTimestampNs: Long = 0L,
    // Upright rotation degrees matching this tracking result
    val rotationDeg: Int = 0,
    // Column-major 3x3 forward homography mapping Screen UV [0..1]^2 -> upright Camera UV [0..1]^2
    val fwdHColMajor: FloatArray = FloatArray(9) { if (it % 4 == 0) 1f else 0f }
)

/**
 * Computes planar homography from 1..4 detected AprilTag markers (4..16 corner correspondences)
 * using Hartley-normalized DLT + 9x9 symmetric Jacobi eigendecomposition + deterministic
 * leave-one-marker-out outlier rejection, then smooths the 4 projected laptop screen corners
 * via 8x One-Euro Filters with gyroscope feed-forward and anti-jump gating on tag transitions.
 */
class HomographyTracker {
    private val cornerFilters = Array(8) { OneEuroFilter(minCutoff = 2.0, beta = 60.0, dCutoff = 2.5) }
    private var hasLock = false
    private var lastVisualTimeSec = 0.0
    private var lastMultiTagTimeSec = -10.0
    private var lastRotationDeg = -1
    private var lastScreenCornersUv = FloatArray(8)
    private var lastInvHColMajor = FloatArray(9) { if (it % 4 == 0) 1f else 0f }
    private var lastFwdHColMajor = FloatArray(9) { if (it % 4 == 0) 1f else 0f }
    private var lastHScreenToCam: DoubleArray? = null

    @Volatile
    private var markerMap: Map<Int, MarkerSpec> = defaultMarkers()

    fun updateMarkerSpecs(specs: List<MarkerSpec>) {
        if (specs.isNotEmpty()) {
            markerMap = specs.associateBy { it.id }
        }
    }

    /**
     * Returns the 4 marker boxes padded by 1.5 quiet-zone cells as 16 floats
     * `[x0, y0, x1, y1, ...]` in Screen UV [0..1]^2 for GPU photometric masking.
     */
    fun markerMaskBoxes(): FloatArray {
        val out = FloatArray(16)
        for (id in 0..3) {
            val s = markerMap[id] ?: continue
            val padX = (s.x1 - s.x0) * 0.25f
            val padY = (s.y1 - s.y0) * 0.25f
            out[id * 4 + 0] = (s.x0 - padX).coerceIn(0f, 1f)
            out[id * 4 + 1] = (s.y0 - padY).coerceIn(0f, 1f)
            out[id * 4 + 2] = (s.x1 + padX).coerceIn(0f, 1f)
            out[id * 4 + 3] = (s.y1 + padY).coerceIn(0f, 1f)
        }
        return out
    }

    /**
     * Computes expanded sensor-space bounding box `[x0, y0, x1, y1]` covering the laptop screen
     * plus 22% bezel/keyboard margin for seeding KLT optical flow corners.
     */
    fun expandedSensorBounds(sensorW: Int, sensorH: Int, rotationDeg: Int): IntArray? {
        if (!hasLock) return null
        val normRot = ((rotationDeg % 360) + 360) % 360
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (i in 0 until 4) {
            val u = lastScreenCornersUv[i * 2]
            val v = lastScreenCornersUv[i * 2 + 1]
            val su: Float
            val sv: Float
            when (normRot) {
                90 -> { su = v; sv = 1f - u }
                180 -> { su = 1f - u; sv = 1f - v }
                270 -> { su = 1f - v; sv = u }
                else -> { su = u; sv = v }
            }
            val px = su * sensorW
            val py = sv * sensorH
            if (px < minX) minX = px
            if (px > maxX) maxX = px
            if (py < minY) minY = py
            if (py > maxY) maxY = py
        }
        val padX = (maxX - minX) * 0.22f
        val padY = (maxY - minY) * 0.22f
        return intArrayOf(
            (minX - padX).roundToInt().coerceIn(0, sensorW - 1),
            (minY - padY).roundToInt().coerceIn(0, sensorH - 1),
            (maxX + padX).roundToInt().coerceIn(0, sensorW - 1),
            (maxY + padY).roundToInt().coerceIn(0, sensorH - 1)
        )
    }

    fun reset() {
        cornerFilters.forEach { it.reset() }
        hasLock = false
        lastHScreenToCam = null
        lastMultiTagTimeSec = -10.0
    }

    /**
     * Predicts 4 sensor-space ROI rectangles `[x0, y0, w, h, ...]` around the 4 corner markers
     * for ultra-fast (~4-8 ms) ROI AprilTag detection. Returns null if no active lock exists.
     */
    fun predictMarkerRois(
        sensorW: Int,
        sensorH: Int,
        rotationDeg: Int,
        hGyroPrevToCurr: DoubleArray?
    ): IntArray? {
        if (!hasLock || sensorW <= 0 || sensorH <= 0) return null
        val hPrev = lastHScreenToCam ?: return null
        val hPred = if (hGyroPrevToCurr != null) mul3x3(hGyroPrevToCurr, hPrev) else hPrev
        val normRot = ((rotationDeg % 360) + 360) % 360

        val rects = ArrayList<Int>(16)
        for (id in 0..3) {
            val spec = markerMap[id] ?: continue
            val sx = doubleArrayOf(spec.x0.toDouble(), spec.x1.toDouble(), spec.x1.toDouble(), spec.x0.toDouble())
            val sy = doubleArrayOf(spec.y0.toDouble(), spec.y0.toDouble(), spec.y1.toDouble(), spec.y1.toDouble())

            var minX = Double.POSITIVE_INFINITY
            var maxX = Double.NEGATIVE_INFINITY
            var minY = Double.POSITIVE_INFINITY
            var maxY = Double.NEGATIVE_INFINITY
            var valid = true
            for (c in 0 until 4) {
                val z = hPred[6] * sx[c] + hPred[7] * sy[c] + hPred[8]
                if (abs(z) < 1e-6) {
                    valid = false
                    break
                }
                val u = (hPred[0] * sx[c] + hPred[1] * sy[c] + hPred[2]) / z
                val v = (hPred[3] * sx[c] + hPred[4] * sy[c] + hPred[5]) / z
                val su: Double
                val sv: Double
                when (normRot) {
                    90 -> { su = v; sv = 1.0 - u }
                    180 -> { su = 1.0 - u; sv = 1.0 - v }
                    270 -> { su = 1.0 - v; sv = u }
                    else -> { su = u; sv = v }
                }
                val px = su * sensorW
                val py = sv * sensorH
                if (px < minX) minX = px
                if (px > maxX) maxX = px
                if (py < minY) minY = py
                if (py > maxY) maxY = py
            }
            if (!valid) continue

            val cx = 0.5 * (minX + maxX)
            val cy = 0.5 * (minY + maxY)
            val tagPx = maxOf(maxX - minX, maxY - minY)
            if (tagPx < 8.0 || cx < -0.15 * sensorW || cx > 1.15 * sensorW || cy < -0.15 * sensorH || cy > 1.15 * sensorH) {
                continue
            }

            val roiSize = if (tagPx > 100.0) {
                (tagPx * 2.0).roundToInt().coerceIn(200, minOf(384, minOf(sensorW, sensorH)))
            } else {
                (tagPx * 2.6).roundToInt().coerceIn(128, minOf(256, minOf(sensorW, sensorH)))
            }
            val x0 = (cx - roiSize * 0.5).roundToInt().coerceIn(0, maxOf(0, sensorW - roiSize))
            val y0 = (cy - roiSize * 0.5).roundToInt().coerceIn(0, maxOf(0, sensorH - roiSize))
            rects.add(x0)
            rects.add(y0)
            rects.add(roiSize)
            rects.add(roiSize)
        }
        return if (rects.isEmpty()) null else rects.toIntArray()
    }

    fun update(
        detections: List<TagDetection>,
        timestampSec: Double,
        timestampNs: Long = 0L,
        rotationDeg: Int = 0,
        hGyroPrevToCurr: DoubleArray? = null
    ): TrackingResult {
        if (lastRotationDeg != -1 && lastRotationDeg != rotationDeg) {
            reset()
        }
        lastRotationDeg = rotationDeg

        // Warp previous corners forward via gyroscope for feed-forward & anti-jump gating
        val predCornersUv: DoubleArray? = if (hasLock) {
            if (hGyroPrevToCurr != null) {
                warpCorners(lastScreenCornersUv, hGyroPrevToCurr)?.takeIf { isValidConvexQuad(it) }
                    ?: DoubleArray(8) { lastScreenCornersUv[it].toDouble() }
            } else {
                DoubleArray(8) { lastScreenCornersUv[it].toDouble() }
            }
        } else {
            null
        }

        // Deduplicate by tag ID keeping highest decision margin
        val bestById = HashMap<Int, TagDetection>(4)
        for (d in detections) {
            if (!markerMap.containsKey(d.id)) continue
            val existing = bestById[d.id]
            if (existing == null || d.decisionMargin > existing.decisionMargin) {
                bestById[d.id] = d
            }
        }

        val validTags = bestById.values.toList()
        if (validTags.isEmpty()) {
            return coastOrDrop(0, timestampSec, timestampNs, rotationDeg, predCornersUv, hGyroPrevToCurr != null)
        }

        // Solve Screen UV -> Camera UV homography H (with leave-one-marker-out outlier rejection)
        val hScreenToCam = solveRobustScreenToCam(validTags)
            ?: return coastOrDrop(validTags.size, timestampSec, timestampNs, rotationDeg, predCornersUv, hGyroPrevToCurr != null)

        // Reject severely inconsistent 2-tag pairs when we already hold a fresh lock
        if (validTags.size == 2 && hasLock && (timestampSec - lastVisualTimeSec) <= 0.45 &&
            maxReprojectionError(hScreenToCam, validTags) > 0.008
        ) {
            return coastOrDrop(validTags.size, timestampSec, timestampNs, rotationDeg, predCornersUv, hGyroPrevToCurr != null)
        }

        // Project 4 canonical laptop screen corners: TL(0,0), TR(1,0), BR(1,1), BL(0,1)
        val rawCorners = projectCanonicalCorners(hScreenToCam)
        val rawValid = rawCorners != null && isValidConvexQuad(rawCorners)

        // Anti-jump gate for 1-marker extrapolation (prevents 17.5x far-corner jumps!)
        if (validTags.size == 1 && hasLock && predCornersUv != null) {
            val recentMulti = (timestampSec - lastMultiTagTimeSec) <= 0.45
            val jumpExceeded = if (!rawValid) {
                true
            } else {
                val maxDist = maxCornerDistance(rawCorners!!, predCornersUv)
                val diag = hypot(predCornersUv[4] - predCornersUv[0], predCornersUv[5] - predCornersUv[1]).coerceAtLeast(0.15)
                if (recentMulti) {
                    maxDist > 0.035 || (maxDist / diag) > 0.06
                } else {
                    maxDist > 0.25
                }
            }

            if (jumpExceeded) {
                // Keep gyro-predicted perspective intact and apply a tiny bounded 2D translation nudge
                // from the single visible tag's reliable center.
                val nudged = applySingleTagCenterNudge(predCornersUv, validTags[0])
                lastVisualTimeSec = timestampSec
                return commitCorners(nudged, validTags.size, timestampSec, timestampNs, rotationDeg, snapFilters = true)
            }
        }

        if (!rawValid || rawCorners == null) {
            return coastOrDrop(validTags.size, timestampSec, timestampNs, rotationDeg, predCornersUv, hGyroPrevToCurr != null)
        }

        // Responsive Genlock One-Euro Filter with KLT/gyro feed-forward
        val cutoff = if (validTags.size == 1) 1.5 else 3.5
        val beta = if (validTags.size == 1) 30.0 else 120.0
        val dCutoff = if (validTags.size == 1) 2.5 else 3.5
        val smoothed = DoubleArray(8)
        for (i in 0 until 8) {
            val f = cornerFilters[i]
            f.minCutoff = cutoff
            f.beta = beta
            f.dCutoff = dCutoff
            smoothed[i] = f.filter(rawCorners[i], timestampSec, predCornersUv?.get(i))
        }

        lastVisualTimeSec = timestampSec
        if (validTags.size >= 2) {
            lastMultiTagTimeSec = timestampSec
        }
        return commitCorners(smoothed, validTags.size, timestampSec, timestampNs, rotationDeg, snapFilters = false)
    }

    private fun applySingleTagCenterNudge(predCorners: DoubleArray, tag: TagDetection): DoubleArray {
        val spec = markerMap[tag.id] ?: return predCorners
        val srcX = doubleArrayOf(0.0, 1.0, 1.0, 0.0)
        val srcY = doubleArrayOf(0.0, 0.0, 1.0, 1.0)
        val hPred = solveNormalizedDLT(
            srcX, srcY,
            doubleArrayOf(predCorners[0], predCorners[2], predCorners[4], predCorners[6]),
            doubleArrayOf(predCorners[1], predCorners[3], predCorners[5], predCorners[7])
        ) ?: return predCorners

        val tcx = 0.5 * (spec.x0 + spec.x1)
        val tcy = 0.5 * (spec.y0 + spec.y1)
        val z = hPred[6] * tcx + hPred[7] * tcy + hPred[8]
        if (abs(z) < 1e-6) return predCorners
        val predU = (hPred[0] * tcx + hPred[1] * tcy + hPred[2]) / z
        val predV = (hPred[3] * tcx + hPred[4] * tcy + hPred[5]) / z

        val measU = 0.25 * (tag.corners[0] + tag.corners[2] + tag.corners[4] + tag.corners[6])
        val measV = 0.25 * (tag.corners[1] + tag.corners[3] + tag.corners[5] + tag.corners[7])
        val du = measU - predU
        val dv = measV - predV
        if (hypot(du, dv) > 0.08) return predCorners

        val gain = 0.35
        return DoubleArray(8) { idx ->
            predCorners[idx] + gain * (if (idx % 2 == 0) du else dv)
        }
    }

    private fun coastOrDrop(
        visibleTags: Int,
        timestampSec: Double,
        timestampNs: Long,
        rotationDeg: Int,
        predCornersUv: DoubleArray?,
        hasMotionDelta: Boolean
    ): TrackingResult {
        val maxCoastSec = if (hasMotionDelta) 0.45 else 0.18
        if (hasLock && predCornersUv != null && (timestampSec - lastVisualTimeSec) <= maxCoastSec) {
            return commitCorners(predCornersUv, visibleTags, timestampSec, timestampNs, rotationDeg, snapFilters = true)
        }
        reset()
        return TrackingResult(false, visibleTags, lastInvHColMajor.copyOf(), lastScreenCornersUv.copyOf(), timestampNs, rotationDeg, lastFwdHColMajor.copyOf())
    }

    private fun commitCorners(
        corners: DoubleArray,
        visibleTags: Int,
        timestampSec: Double,
        timestampNs: Long,
        rotationDeg: Int,
        snapFilters: Boolean
    ): TrackingResult {
        val srcX = doubleArrayOf(0.0, 1.0, 1.0, 0.0)
        val srcY = doubleArrayOf(0.0, 0.0, 1.0, 1.0)
        val dstX = doubleArrayOf(corners[0], corners[2], corners[4], corners[6])
        val dstY = doubleArrayOf(corners[1], corners[3], corners[5], corners[7])

        val invHRowMajor = solveNormalizedDLT(dstX, dstY, srcX, srcY)
            ?: return TrackingResult(false, visibleTags, lastInvHColMajor.copyOf(), lastScreenCornersUv.copyOf(), timestampNs, rotationDeg, lastFwdHColMajor.copyOf())
        val fwdH = solveNormalizedDLT(srcX, srcY, dstX, dstY)

        // Sign-normalize so (invH * center).z > 0 (lets fragment shader reject vanishing-line ghosts via p.z > 1e-5)
        val cx = (corners[0] + corners[2] + corners[4] + corners[6]) * 0.25
        val cy = (corners[1] + corners[3] + corners[5] + corners[7]) * 0.25
        val centerZ = invHRowMajor[6] * cx + invHRowMajor[7] * cy + invHRowMajor[8]
        val sign = if (centerZ < 0.0) -1.0 else 1.0

        val colMajor = FloatArray(9)
        colMajor[0] = (invHRowMajor[0] * sign).toFloat()
        colMajor[1] = (invHRowMajor[3] * sign).toFloat()
        colMajor[2] = (invHRowMajor[6] * sign).toFloat()
        colMajor[3] = (invHRowMajor[1] * sign).toFloat()
        colMajor[4] = (invHRowMajor[4] * sign).toFloat()
        colMajor[5] = (invHRowMajor[7] * sign).toFloat()
        colMajor[6] = (invHRowMajor[2] * sign).toFloat()
        colMajor[7] = (invHRowMajor[5] * sign).toFloat()
        colMajor[8] = (invHRowMajor[8] * sign).toFloat()

        val fwdColMajor = FloatArray(9) { if (it % 4 == 0) 1f else 0f }
        if (fwdH != null) {
            val fz = fwdH[6] * 0.5 + fwdH[7] * 0.5 + fwdH[8]
            val fSign = if (fz < 0.0) -1.0 else 1.0
            fwdColMajor[0] = (fwdH[0] * fSign).toFloat(); fwdColMajor[1] = (fwdH[3] * fSign).toFloat(); fwdColMajor[2] = (fwdH[6] * fSign).toFloat()
            fwdColMajor[3] = (fwdH[1] * fSign).toFloat(); fwdColMajor[4] = (fwdH[4] * fSign).toFloat(); fwdColMajor[5] = (fwdH[7] * fSign).toFloat()
            fwdColMajor[6] = (fwdH[2] * fSign).toFloat(); fwdColMajor[7] = (fwdH[5] * fSign).toFloat(); fwdColMajor[8] = (fwdH[8] * fSign).toFloat()
        }

        if (snapFilters) {
            for (i in 0 until 8) cornerFilters[i].snapState(corners[i], timestampSec)
        }

        val cornersFloat = FloatArray(8) { corners[it].toFloat() }
        lastScreenCornersUv = cornersFloat
        lastInvHColMajor = colMajor
        lastFwdHColMajor = fwdColMajor
        lastHScreenToCam = fwdH
        hasLock = true

        return TrackingResult(true, visibleTags, colMajor, cornersFloat, timestampNs, rotationDeg, fwdColMajor)
    }

    private fun warpCorners(corners: FloatArray, h: DoubleArray): DoubleArray? {
        val out = DoubleArray(8)
        for (i in 0 until 4) {
            val x = corners[i * 2].toDouble()
            val y = corners[i * 2 + 1].toDouble()
            val z = h[6] * x + h[7] * y + h[8]
            if (abs(z) < 1e-6) return null
            out[i * 2] = (h[0] * x + h[1] * y + h[2]) / z
            out[i * 2 + 1] = (h[3] * x + h[4] * y + h[5]) / z
        }
        return out
    }

    private fun projectCanonicalCorners(h: DoubleArray): DoubleArray? {
        val out = DoubleArray(8)
        val srcX = doubleArrayOf(0.0, 1.0, 1.0, 0.0)
        val srcY = doubleArrayOf(0.0, 0.0, 1.0, 1.0)
        for (i in 0 until 4) {
            val z = h[6] * srcX[i] + h[7] * srcY[i] + h[8]
            if (abs(z) < 1e-6) return null
            out[i * 2] = (h[0] * srcX[i] + h[1] * srcY[i] + h[2]) / z
            out[i * 2 + 1] = (h[3] * srcX[i] + h[4] * srcY[i] + h[5]) / z
        }
        return out
    }

    private fun maxCornerDistance(a: DoubleArray, b: DoubleArray): Double {
        var maxD = 0.0
        for (i in 0 until 4) {
            val d = hypot(a[i * 2] - b[i * 2], a[i * 2 + 1] - b[i * 2 + 1])
            if (d > maxD) maxD = d
        }
        return maxD
    }

    private fun solveRobustScreenToCam(tags: List<TagDetection>): DoubleArray? {
        val fullH = solveFromTagSubset(tags) ?: return null
        if (tags.size <= 2) return fullH

        val maxErr = maxReprojectionError(fullH, tags)
        if (maxErr <= 0.0025) return fullH // <= ~1.8 px on 720p

        // Leave-one-marker-out deterministic outlier check
        var bestH = fullH
        var bestErr = maxErr
        for (skipIdx in tags.indices) {
            val sub = tags.filterIndexed { idx, _ -> idx != skipIdx }
            val h = solveFromTagSubset(sub) ?: continue
            val err = maxReprojectionError(h, sub)
            if (err < bestErr) {
                bestErr = err
                bestH = h
            }
        }
        return bestH
    }

    private fun solveFromTagSubset(tags: List<TagDetection>): DoubleArray? {
        val n = tags.size * 4
        val sx = DoubleArray(n)
        val sy = DoubleArray(n)
        val dx = DoubleArray(n)
        val dy = DoubleArray(n)
        var k = 0
        for (tag in tags) {
            val spec = markerMap[tag.id] ?: continue
            // AprilRobotics corner order verified in apriltag.c:
            // p[0] = BL (x0, y1), p[1] = BR (x1, y1), p[2] = TR (x1, y0), p[3] = TL (x0, y0)
            sx[k] = spec.x0.toDouble(); sy[k] = spec.y1.toDouble(); dx[k] = tag.corners[0].toDouble(); dy[k] = tag.corners[1].toDouble(); k++
            sx[k] = spec.x1.toDouble(); sy[k] = spec.y1.toDouble(); dx[k] = tag.corners[2].toDouble(); dy[k] = tag.corners[3].toDouble(); k++
            sx[k] = spec.x1.toDouble(); sy[k] = spec.y0.toDouble(); dx[k] = tag.corners[4].toDouble(); dy[k] = tag.corners[5].toDouble(); k++
            sx[k] = spec.x0.toDouble(); sy[k] = spec.y0.toDouble(); dx[k] = tag.corners[6].toDouble(); dy[k] = tag.corners[7].toDouble(); k++
        }
        if (k < 4) return null
        return solveNormalizedDLT(sx, sy, dx, dy)
    }

    private fun maxReprojectionError(h: DoubleArray, tags: List<TagDetection>): Double {
        var maxErr = 0.0
        for (tag in tags) {
            val spec = markerMap[tag.id] ?: continue
            val px = doubleArrayOf(spec.x0.toDouble(), spec.x1.toDouble(), spec.x1.toDouble(), spec.x0.toDouble())
            val py = doubleArrayOf(spec.y1.toDouble(), spec.y1.toDouble(), spec.y0.toDouble(), spec.y0.toDouble())
            for (c in 0 until 4) {
                val z = h[6] * px[c] + h[7] * py[c] + h[8]
                if (abs(z) < 1e-6) return 1e9
                val u = (h[0] * px[c] + h[1] * py[c] + h[2]) / z
                val v = (h[3] * px[c] + h[4] * py[c] + h[5]) / z
                val err = hypot(u - tag.corners[c * 2], v - tag.corners[c * 2 + 1])
                if (err > maxErr) maxErr = err
            }
        }
        return maxErr
    }

    private fun isValidConvexQuad(c: DoubleArray): Boolean {
        for (v in c) {
            if (!v.isFinite() || v < -0.8 || v > 1.8) return false
        }
        var area2 = 0.0
        for (i in 0 until 4) {
            val i1 = (i + 1) % 4
            val i2 = (i + 2) % 4
            val e1x = c[i1 * 2] - c[i * 2]
            val e1y = c[i1 * 2 + 1] - c[i * 2 + 1]
            val e2x = c[i2 * 2] - c[i1 * 2]
            val e2y = c[i2 * 2 + 1] - c[i1 * 2 + 1]
            val cross = e1x * e2y - e1y * e2x
            if (cross <= 1e-5) return false
            area2 += c[i * 2] * c[i1 * 2 + 1] - c[i1 * 2] * c[i * 2 + 1]
        }
        val area = abs(area2) * 0.5
        return area > 0.005 && area < 4.0
    }

    companion object {
        /**
         * Estimates a robust 8-DoF frame-to-frame delta homography `H_klt` from packed KLT
         * optical flow pairs `[prevU, prevV, currU, currV, ...]` using deterministic 24-trial
         * RANSAC + final Hartley DLT refit over all inliers (< 0.005 UV error).
         */
        fun solveRansacDeltaHomography(kltPairs: FloatArray): DoubleArray? {
            val n = kltPairs.size / 4
            if (n < 8) return null

            val sx = DoubleArray(n)
            val sy = DoubleArray(n)
            val dx = DoubleArray(n)
            val dy = DoubleArray(n)
            for (i in 0 until n) {
                sx[i] = kltPairs[i * 4 + 0].toDouble()
                sy[i] = kltPairs[i * 4 + 1].toDouble()
                dx[i] = kltPairs[i * 4 + 2].toDouble()
                dy[i] = kltPairs[i * 4 + 3].toDouble()
            }

            var bestInliers = 0
            var bestH: DoubleArray? = null
            val subSx = DoubleArray(4)
            val subSy = DoubleArray(4)
            val subDx = DoubleArray(4)
            val subDy = DoubleArray(4)
            var rng = 0x9E3779B9L

            for (trial in 0 until 24) {
                // Pick 4 distinct indices deterministically
                val idx = IntArray(4)
                var ok = true
                for (k in 0 until 4) {
                    rng = (rng * 1103515245L + 12345L) and 0x7FFFFFFFL
                    var cand = (rng % n).toInt()
                    var tries = 0
                    while ((0 until k).any { idx[it] == cand } && tries < n) {
                        cand = (cand + 1) % n
                        tries++
                    }
                    if (tries >= n) { ok = false; break }
                    idx[k] = cand
                    subSx[k] = sx[cand]; subSy[k] = sy[cand]
                    subDx[k] = dx[cand]; subDy[k] = dy[cand]
                }
                if (!ok) continue

                val h = solveNormalizedDLT(subSx, subSy, subDx, subDy) ?: continue
                var count = 0
                for (i in 0 until n) {
                    val z = h[6] * sx[i] + h[7] * sy[i] + h[8]
                    if (abs(z) < 1e-6) continue
                    val pu = (h[0] * sx[i] + h[1] * sy[i] + h[2]) / z
                    val pv = (h[3] * sx[i] + h[4] * sy[i] + h[5]) / z
                    if (hypot(pu - dx[i], pv - dy[i]) < 0.0055) {
                        count++
                    }
                }
                if (count > bestInliers) {
                    bestInliers = count
                    bestH = h
                }
            }

            val seedH = bestH ?: return null
            if (bestInliers < 6) return null

            // Refit Hartley DLT over all inliers
            val inSx = DoubleArray(bestInliers)
            val inSy = DoubleArray(bestInliers)
            val inDx = DoubleArray(bestInliers)
            val inDy = DoubleArray(bestInliers)
            var m = 0
            for (i in 0 until n) {
                val z = seedH[6] * sx[i] + seedH[7] * sy[i] + seedH[8]
                if (abs(z) < 1e-6) continue
                val pu = (seedH[0] * sx[i] + seedH[1] * sy[i] + seedH[2]) / z
                val pv = (seedH[3] * sx[i] + seedH[4] * sy[i] + seedH[5]) / z
                if (hypot(pu - dx[i], pv - dy[i]) < 0.0055 && m < bestInliers) {
                    inSx[m] = sx[i]; inSy[m] = sy[i]
                    inDx[m] = dx[i]; inDy[m] = dy[i]
                    m++
                }
            }
            if (m < 6) return seedH
            return solveNormalizedDLT(
                inSx.copyOf(m), inSy.copyOf(m), inDx.copyOf(m), inDy.copyOf(m)
            ) ?: seedH
        }

        private fun defaultMarkers(): Map<Int, MarkerSpec> {
            return mapOf(
                0 to MarkerSpec(0, 0.016f, 0.025f, 0.073f, 0.113f),
                1 to MarkerSpec(1, 0.927f, 0.025f, 0.984f, 0.113f),
                2 to MarkerSpec(2, 0.927f, 0.887f, 0.984f, 0.975f),
                3 to MarkerSpec(3, 0.016f, 0.887f, 0.073f, 0.975f)
            )
        }

        fun solveNormalizedDLT(
            srcX: DoubleArray,
            srcY: DoubleArray,
            dstX: DoubleArray,
            dstY: DoubleArray
        ): DoubleArray? {
            val n = srcX.size
            if (n < 4) return null

            val (nsx, nsy, tSrc) = normalizePoints(srcX, srcY) ?: return null
            val (ndx, ndy, tDst) = normalizePoints(dstX, dstY) ?: return null

            val m = Array(9) { DoubleArray(9) }
            val r1 = DoubleArray(9)
            val r2 = DoubleArray(9)
            for (i in 0 until n) {
                val x = nsx[i]
                val y = nsy[i]
                val u = ndx[i]
                val v = ndy[i]

                r1[0] = -x; r1[1] = -y; r1[2] = -1.0
                r1[3] = 0.0; r1[4] = 0.0; r1[5] = 0.0
                r1[6] = u * x; r1[7] = u * y; r1[8] = u

                r2[0] = 0.0; r2[1] = 0.0; r2[2] = 0.0
                r2[3] = -x; r2[4] = -y; r2[5] = -1.0
                r2[6] = v * x; r2[7] = v * y; r2[8] = v

                for (a in 0 until 9) {
                    val r1a = r1[a]
                    val r2a = r2[a]
                    for (b in a until 9) {
                        val vAdd = r1a * r1[b] + r2a * r2[b]
                        m[a][b] += vAdd
                        if (a != b) m[b][a] += vAdd
                    }
                }
            }

            val hNorm = smallestEigenvector9x9(m) ?: return null
            val tDstInv = invertSimilarity(tDst)
            val tmp = mul3x3(hNorm, tSrc)
            val h = mul3x3(tDstInv, tmp)

            var norm2 = 0.0
            for (v in h) norm2 += v * v
            val norm = sqrt(norm2)
            if (norm < 1e-12 || !norm.isFinite()) return null
            for (i in 0 until 9) h[i] /= norm
            return h
        }

        private data class NormResult(val nx: DoubleArray, val ny: DoubleArray, val t: DoubleArray)

        private fun normalizePoints(xs: DoubleArray, ys: DoubleArray): NormResult? {
            val n = xs.size
            var cx = 0.0
            var cy = 0.0
            for (i in 0 until n) {
                cx += xs[i]
                cy += ys[i]
            }
            cx /= n
            cy /= n

            var meanDist = 0.0
            for (i in 0 until n) {
                meanDist += hypot(xs[i] - cx, ys[i] - cy)
            }
            meanDist /= n
            if (meanDist < 1e-9) return null

            val s = sqrt(2.0) / meanDist
            val nx = DoubleArray(n) { (xs[it] - cx) * s }
            val ny = DoubleArray(n) { (ys[it] - cy) * s }
            val t = doubleArrayOf(
                s, 0.0, -s * cx,
                0.0, s, -s * cy,
                0.0, 0.0, 1.0
            )
            return NormResult(nx, ny, t)
        }

        private fun invertSimilarity(t: DoubleArray): DoubleArray {
            val invS = 1.0 / t[0]
            return doubleArrayOf(
                invS, 0.0, -t[2] * invS,
                0.0, invS, -t[5] * invS,
                0.0, 0.0, 1.0
            )
        }

        private fun mul3x3(a: DoubleArray, b: DoubleArray): DoubleArray {
            val out = DoubleArray(9)
            for (r in 0 until 3) {
                for (c in 0 until 3) {
                    out[r * 3 + c] =
                        a[r * 3 + 0] * b[0 * 3 + c] +
                        a[r * 3 + 1] * b[1 * 3 + c] +
                        a[r * 3 + 2] * b[2 * 3 + c]
                }
            }
            return out
        }

        private fun smallestEigenvector9x9(a: Array<DoubleArray>): DoubleArray? {
            val n = 9
            val v = Array(n) { i -> DoubleArray(n) { j -> if (i == j) 1.0 else 0.0 } }

            for (iter in 0 until 400) {
                var p = 0
                var q = 1
                var maxOff = 0.0
                for (i in 0 until n) {
                    for (j in i + 1 until n) {
                        val av = abs(a[i][j])
                        if (av > maxOff) {
                            maxOff = av
                            p = i
                            q = j
                        }
                    }
                }
                if (maxOff < 1e-14) break

                val app = a[p][p]
                val aqq = a[q][q]
                val apq = a[p][q]
                val theta = 0.5 * atan2(2.0 * apq, aqq - app)
                val c = cos(theta)
                val s = sin(theta)

                for (i in 0 until n) {
                    if (i != p && i != q) {
                        val aip = a[i][p]
                        val aiq = a[i][q]
                        a[i][p] = c * aip - s * aiq
                        a[p][i] = a[i][p]
                        a[i][q] = s * aip + c * aiq
                        a[q][i] = a[i][q]
                    }
                }
                a[p][p] = c * c * app - 2.0 * s * c * apq + s * s * aqq
                a[q][q] = s * s * app + 2.0 * s * c * apq + c * c * aqq
                a[p][q] = 0.0
                a[q][p] = 0.0

                for (i in 0 until n) {
                    val vip = v[i][p]
                    val viq = v[i][q]
                    v[i][p] = c * vip - s * viq
                    v[i][q] = s * vip + c * viq
                }
            }

            var minIdx = 0
            var minVal = a[0][0]
            for (i in 1 until n) {
                if (a[i][i] < minVal) {
                    minVal = a[i][i]
                    minIdx = i
                }
            }
            return DoubleArray(n) { row -> v[row][minIdx] }
        }
    }
}
