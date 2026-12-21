package com.screenar.app.tracking

import java.nio.ByteBuffer

data class MarkerSpec(
    val id: Int,
    val x0: Float,
    val y0: Float,
    val x1: Float,
    val y1: Float
)

data class TagDetection(
    val id: Int,
    // 4 corners in upright normalized [0..1]x[0..1] top-left coordinates:
    // index 0 = BL, 1 = BR, 2 = TR, 3 = TL (verified against AprilRobotics apriltag.c)
    val corners: FloatArray, // length 8: [p0u, p0v, p1u, p1v, p2u, p2v, p3u, p3v]
    val decisionMargin: Float
)

class AprilTagDetector : AutoCloseable {
    companion object {
        init {
            System.loadLibrary("screenar_apriltag")
        }
    }

    private var nativePtr: Long = nativeCreate()

    fun packYuvForGenlock(
        yIn: ByteBuffer, yOff: Int, yRowStride: Int, yPixStride: Int,
        uIn: ByteBuffer, uOff: Int, uRowStride: Int, uPixStride: Int,
        vIn: ByteBuffer, vOff: Int, vRowStride: Int, vPixStride: Int,
        width: Int, height: Int,
        yOut: ByteBuffer, uOut: ByteBuffer, vOut: ByteBuffer
    ): Boolean {
        val ptr = nativePtr
        if (ptr == 0L) return false
        return nativePackYuv(
            ptr,
            yIn, yOff, yRowStride, yPixStride,
            uIn, uOff, uRowStride, uPixStride,
            vIn, vOff, vRowStride, vPixStride,
            width, height,
            yOut, uOut, vOut
        )
    }

    fun seedKlt(x0Full: Int, y0Full: Int, x1Full: Int, y1Full: Int): Int {
        val ptr = nativePtr
        if (ptr == 0L) return 0
        return nativeSeedKlt(ptr, x0Full, y0Full, x1Full, y1Full)
    }

    fun resetKlt() {
        val ptr = nativePtr
        if (ptr != 0L) nativeResetKlt(ptr)
    }

    /**
     * Runs 4-level pyramidal KLT optical flow with forward-backward consistency check
     * against the half-res Y-plane prepared by `packYuvForGenlock`.
     * Returns packed `[prevU0, prevV0, currU0, currV0, ...]` in upright normalized UV coords.
     */
    fun trackKlt(rotationDeg: Int): FloatArray {
        val ptr = nativePtr
        if (ptr == 0L) return FloatArray(0)
        return nativeTrackKlt(ptr, rotationDeg)
    }

    fun detect(
        yBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        rotationDeg: Int,
        roiRects: IntArray? = null
    ): List<TagDetection> {
        val ptr = nativePtr
        if (ptr == 0L) return emptyList()
        val bufOffset = yBuffer.position()
        val raw = nativeDetect(ptr, yBuffer, bufOffset, width, height, rowStride, pixelStride, rotationDeg, roiRects)
        val count = raw.size / 10
        if (count == 0) return emptyList()

        val result = ArrayList<TagDetection>(count)
        for (i in 0 until count) {
            val base = i * 10
            val id = raw[base].toInt()
            val corners = FloatArray(8)
            System.arraycopy(raw, base + 1, corners, 0, 8)
            val margin = raw[base + 9]
            result.add(TagDetection(id, corners, margin))
        }
        return result
    }

    override fun close() {
        val ptr = nativePtr
        if (ptr != 0L) {
            nativePtr = 0L
            nativeDestroy(ptr)
        }
    }

    private external fun nativeCreate(): Long
    private external fun nativeDestroy(ptr: Long)
    private external fun nativePackYuv(
        ptr: Long,
        yIn: ByteBuffer, yOff: Int, yRowStride: Int, yPixStride: Int,
        uIn: ByteBuffer, uOff: Int, uRowStride: Int, uPixStride: Int,
        vIn: ByteBuffer, vOff: Int, vRowStride: Int, vPixStride: Int,
        width: Int, height: Int,
        yOut: ByteBuffer, uOut: ByteBuffer, vOut: ByteBuffer
    ): Boolean

    private external fun nativeSeedKlt(ptr: Long, x0Full: Int, y0Full: Int, x1Full: Int, y1Full: Int): Int
    private external fun nativeResetKlt(ptr: Long)
    private external fun nativeTrackKlt(ptr: Long, rotationDeg: Int): FloatArray
    private external fun nativeDetect(
        ptr: Long,
        yBuffer: ByteBuffer,
        bufOffset: Int,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        rotationDeg: Int,
        roiRects: IntArray?
    ): FloatArray
}
