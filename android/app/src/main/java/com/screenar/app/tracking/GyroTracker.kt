package com.screenar.app.tracking

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-JVM quaternion & projective homography math for 60 FPS gyroscope compensation.
 */
object GyroMath {

    /**
     * Computes normalized UV focal lengths `(fu, fv)` in upright display-oriented Camera UV space,
     * accounting for 16:9 sensor center-crop and portrait/landscape axis swap (`camRotDeg`).
     */
    fun computeNormalizedFocalLengths(
        focalLengthMm: Float,
        sensorWidthMm: Float,
        sensorHeightMm: Float,
        streamWidth: Int,
        streamHeight: Int,
        camRotDeg: Int
    ): Pair<Float, Float> {
        val sw = if (sensorWidthMm > 0.1f) sensorWidthMm else 6.4f
        val sh = if (sensorHeightMm > 0.1f) sensorHeightMm else 4.8f
        val fl = if (focalLengthMm > 0.1f) focalLengthMm else sw * 0.76f

        val sensorAspect = sw / sh
        val streamAspect = streamWidth.toFloat() / maxOf(1, streamHeight).toFloat()
        val cropW: Float
        val cropH: Float
        if (streamAspect >= sensorAspect) {
            cropW = sw
            cropH = sw / streamAspect
        } else {
            cropH = sh
            cropW = sh * streamAspect
        }
        val fxSensor = fl / cropW
        val fySensor = fl / cropH
        val normRot = ((camRotDeg % 360) + 360) % 360
        return if (normRot == 90 || normRot == 270) {
            fySensor to fxSensor
        } else {
            fxSensor to fySensor
        }
    }

    /**
     * Multiplies two column-major 3x3 matrices: `out = a * b` (aliasing-safe via local temporaries).
     */
    fun mulColMajor3x3(a: FloatArray, b: FloatArray, out: FloatArray) {
        val r0c0 = a[0] * b[0] + a[3] * b[1] + a[6] * b[2]
        val r1c0 = a[1] * b[0] + a[4] * b[1] + a[7] * b[2]
        val r2c0 = a[2] * b[0] + a[5] * b[1] + a[8] * b[2]

        val r0c1 = a[0] * b[3] + a[3] * b[4] + a[6] * b[5]
        val r1c1 = a[1] * b[3] + a[4] * b[4] + a[7] * b[5]
        val r2c1 = a[2] * b[3] + a[5] * b[4] + a[8] * b[5]

        val r0c2 = a[0] * b[6] + a[3] * b[7] + a[6] * b[8]
        val r1c2 = a[1] * b[6] + a[4] * b[7] + a[7] * b[8]
        val r2c2 = a[2] * b[6] + a[5] * b[7] + a[8] * b[8]

        out[0] = r0c0; out[1] = r1c0; out[2] = r2c0
        out[3] = r0c1; out[4] = r1c1; out[5] = r2c1
        out[6] = r0c2; out[7] = r1c2; out[8] = r2c2
    }

    /**
     * Converts device-frame relative rotation `R_D` (row-major 3x3) into upright rear camera frame
     * `R_C = R_{C<-D}(phi) * R_D * R_{C<-D}(phi)` for display rotation `displayRotDeg` (0, 90, 180, 270).
     */
    internal fun deviceToUprightCameraRotation(rD: DoubleArray, displayRotDeg: Int, outRC: DoubleArray) {
        val phi = ((displayRotDeg % 360) + 360) % 360
        // R_{C<-D}(phi) = [[c, -s, 0], [-s, -c, 0], [0, 0, -1]] (symmetric involution)
        val c: Double
        val s: Double
        when (phi) {
            90 -> { c = 0.0; s = 1.0 }
            180 -> { c = -1.0; s = 0.0 }
            270 -> { c = 0.0; s = -1.0 }
            else -> { c = 1.0; s = 0.0 }
        }
        val m00 = c;  val m01 = -s
        val m10 = -s; val m11 = -c

        // T = R_{C<-D} * R_D
        val t00 = m00 * rD[0] + m01 * rD[3]
        val t01 = m00 * rD[1] + m01 * rD[4]
        val t02 = m00 * rD[2] + m01 * rD[5]

        val t10 = m10 * rD[0] + m11 * rD[3]
        val t11 = m10 * rD[1] + m11 * rD[4]
        val t12 = m10 * rD[2] + m11 * rD[5]

        val t20 = -rD[6]
        val t21 = -rD[7]
        val t22 = -rD[8]

        // outRC = T * R_{C<-D}
        outRC[0] = t00 * m00 + t01 * m10
        outRC[1] = t00 * m01 + t01 * m11
        outRC[2] = -t02

        outRC[3] = t10 * m00 + t11 * m10
        outRC[4] = t10 * m01 + t11 * m11
        outRC[5] = -t12

        outRC[6] = t20 * m00 + t21 * m10
        outRC[7] = t20 * m01 + t21 * m11
        outRC[8] = -t22
    }

    /**
     * Computes `H = K_uv * R * K_uv^-1` in row-major `DoubleArray(9)`, where `K_uv` has
     * focal lengths `(fu, fv)` and principal point `(0.5, 0.5)`.
     */
    internal fun rotationToUvHomographyRowMajor(r: DoubleArray, fu: Double, fv: Double, outH: DoubleArray) {
        val invFu = 1.0 / fu
        val invFv = 1.0 / fv
        val cx = 0.5
        val cy = 0.5

        // First B = R * K^-1
        val b00 = r[0] * invFu
        val b01 = r[1] * invFv
        val b02 = -cx * b00 - cy * b01 + r[2]

        val b10 = r[3] * invFu
        val b11 = r[4] * invFv
        val b12 = -cx * b10 - cy * b11 + r[5]

        val b20 = r[6] * invFu
        val b21 = r[7] * invFv
        val b22 = -cx * b20 - cy * b21 + r[8]

        // Then H = K * B
        outH[0] = fu * b00 + cx * b20
        outH[1] = fu * b01 + cx * b21
        outH[2] = fu * b02 + cx * b22

        outH[3] = fv * b10 + cy * b20
        outH[4] = fv * b11 + cy * b21
        outH[5] = fv * b12 + cy * b22

        outH[6] = b20
        outH[7] = b21
        outH[8] = b22
    }

    internal fun quatToRotMatRowMajor(w: Double, x: Double, y: Double, z: Double, outR: DoubleArray) {
        val xx = x * x; val yy = y * y; val zz = z * z
        val xy = x * y; val xz = x * z; val yz = y * z
        val wx = w * x; val wy = w * y; val wz = w * z

        outR[0] = 1.0 - 2.0 * (yy + zz)
        outR[1] = 2.0 * (xy - wz)
        outR[2] = 2.0 * (xz + wy)

        outR[3] = 2.0 * (xy + wz)
        outR[4] = 1.0 - 2.0 * (xx + zz)
        outR[5] = 2.0 * (yz - wx)

        outR[6] = 2.0 * (xz - wy)
        outR[7] = 2.0 * (yz + wx)
        outR[8] = 1.0 - 2.0 * (xx + yy)
    }
}

/**
 * Lock-protected zero-GC ring buffer storing integrated device orientation quaternions
 * `q_{W<-D}(t)` from 200-400 Hz gyroscope or game-rotation-vector samples.
 * Pure JVM (zero Android imports) for deterministic JUnit testing.
 */
class GyroRingBuffer(private val capacity: Int = 1024) {
    private val lock = Any()
    private val tsNs = LongArray(capacity)
    private val qw = FloatArray(capacity)
    private val qx = FloatArray(capacity)
    private val qy = FloatArray(capacity)
    private val qz = FloatArray(capacity)

    private var head = 0
    private var size = 0

    // Current integrated orientation for raw TYPE_GYROSCOPE
    private var curW = 1.0
    private var curX = 0.0
    private var curY = 0.0
    private var curZ = 0.0
    private var lastGyroTsNs = 0L

    fun reset() {
        synchronized(lock) {
            head = 0
            size = 0
            curW = 1.0; curX = 0.0; curY = 0.0; curZ = 0.0
            lastGyroTsNs = 0L
        }
    }

    fun latestTimestampNs(): Long = synchronized(lock) {
        if (size == 0) 0L else tsNs[(head - 1 + capacity) % capacity]
    }

    fun pushGyroSample(timestampNs: Long, wx: Float, wy: Float, wz: Float) {
        synchronized(lock) {
            if (lastGyroTsNs == 0L || timestampNs <= lastGyroTsNs) {
                lastGyroTsNs = timestampNs
                appendLocked(timestampNs, curW.toFloat(), curX.toFloat(), curY.toFloat(), curZ.toFloat())
                return
            }
            val dt = (timestampNs - lastGyroTsNs) * 1e-9
            lastGyroTsNs = timestampNs
            if (dt > 0.25) {
                appendLocked(timestampNs, curW.toFloat(), curX.toFloat(), curY.toFloat(), curZ.toFloat())
                return
            }

            val omegaMag = sqrt((wx * wx + wy * wy + wz * wz).toDouble())
            val theta = omegaMag * dt
            if (theta > 1e-9) {
                val half = 0.5 * theta
                val s = sin(half) / omegaMag
                val dw = cos(half)
                val dx = wx * s
                val dy = wy * s
                val dz = wz * s

                // q_{W<-D}(t+dt) = q_{W<-D}(t) * dq
                val nw = curW * dw - curX * dx - curY * dy - curZ * dz
                val nx = curW * dx + curX * dw + curY * dz - curZ * dy
                val ny = curW * dy - curX * dz + curY * dw + curZ * dx
                val nz = curW * dz + curX * dy - curY * dx + curZ * dw
                val invNorm = 1.0 / sqrt(nw * nw + nx * nx + ny * ny + nz * nz)
                curW = nw * invNorm
                curX = nx * invNorm
                curY = ny * invNorm
                curZ = nz * invNorm
            }
            appendLocked(timestampNs, curW.toFloat(), curX.toFloat(), curY.toFloat(), curZ.toFloat())
        }
    }

    fun pushRotationQuaternion(timestampNs: Long, w: Float, x: Float, y: Float, z: Float) {
        synchronized(lock) {
            val norm = sqrt((w * w + x * x + y * y + z * z).toDouble())
            if (norm < 1e-6) return
            val inv = (1.0 / norm).toFloat()
            appendLocked(timestampNs, w * inv, x * inv, y * inv, z * inv)
        }
    }

    private fun appendLocked(t: Long, w: Float, x: Float, y: Float, z: Float) {
        tsNs[head] = t
        qw[head] = w
        qx[head] = x
        qy[head] = y
        qz[head] = z
        head = (head + 1) % capacity
        if (size < capacity) size++
    }

    private fun lookupQuatLocked(targetNs: Long, outQ: DoubleArray): Boolean {
        if (size == 0) return false
        val oldestIdx = (head - size + capacity) % capacity
        val newestIdx = (head - 1 + capacity) % capacity
        val tOld = tsNs[oldestIdx]
        val tNew = tsNs[newestIdx]
        if (targetNs <= tOld) {
            outQ[0] = qw[oldestIdx].toDouble(); outQ[1] = qx[oldestIdx].toDouble()
            outQ[2] = qy[oldestIdx].toDouble(); outQ[3] = qz[oldestIdx].toDouble()
            return true
        }
        if (targetNs >= tNew) {
            outQ[0] = qw[newestIdx].toDouble(); outQ[1] = qx[newestIdx].toDouble()
            outQ[2] = qy[newestIdx].toDouble(); outQ[3] = qz[newestIdx].toDouble()
            return true
        }
        // Binary search in logical range [0 .. size-1]
        var lo = 0
        var hi = size - 1
        while (lo + 1 < hi) {
            val mid = (lo + hi) ushr 1
            val idx = (oldestIdx + mid) % capacity
            if (tsNs[idx] <= targetNs) lo = mid else hi = mid
        }
        val i0 = (oldestIdx + lo) % capacity
        val i1 = (oldestIdx + hi) % capacity
        val dt = (tsNs[i1] - tsNs[i0]).toDouble()
        val alpha = if (dt > 0.0) ((targetNs - tsNs[i0]).toDouble() / dt).coerceIn(0.0, 1.0) else 0.0

        var w1 = qw[i1].toDouble(); var x1 = qx[i1].toDouble()
        var y1 = qy[i1].toDouble(); var z1 = qz[i1].toDouble()
        val w0 = qw[i0].toDouble(); val x0 = qx[i0].toDouble()
        val y0 = qy[i0].toDouble(); val z0 = qz[i0].toDouble()

        var dot = w0 * w1 + x0 * x1 + y0 * y1 + z0 * z1
        if (dot < 0.0) {
            dot = -dot; w1 = -w1; x1 = -x1; y1 = -y1; z1 = -z1
        }
        val s0: Double
        val s1: Double
        if (dot > 0.9995) {
            s0 = 1.0 - alpha
            s1 = alpha
        } else {
            val omega = acos(dot.coerceIn(-1.0, 1.0))
            val invSin = 1.0 / sin(omega)
            s0 = sin((1.0 - alpha) * omega) * invSin
            s1 = sin(alpha * omega) * invSin
        }
        val rw = s0 * w0 + s1 * w1
        val rx = s0 * x0 + s1 * x1
        val ry = s0 * y0 + s1 * y1
        val rz = s0 * z0 + s1 * z1
        val inv = 1.0 / sqrt(rw * rw + rx * rx + ry * ry + rz * rz)
        outQ[0] = rw * inv; outQ[1] = rx * inv; outQ[2] = ry * inv; outQ[3] = rz * inv
        return true
    }

    /**
     * Computes `R_C = R_{C(tTo) <- C(tFrom)}` (row-major 3x3). Returns `false` if unavailable or delta > 600ms.
     */
    private fun computeRelativeCameraRotation(
        tFromNs: Long,
        tToNs: Long,
        displayRotDeg: Int,
        outRC: DoubleArray
    ): Boolean {
        if (abs(tToNs - tFromNs) > 600_000_000L) return false
        val q1 = DoubleArray(4)
        val q2 = DoubleArray(4)
        synchronized(lock) {
            if (size < 2) return false
            val latest = tsNs[(head - 1 + capacity) % capacity]
            // Self-guard if camera clock domain differs from sensor clock domain by > 2s
            var qFrom = tFromNs
            var qTo = tToNs
            if (abs(qTo - latest) > 2_000_000_000L) {
                val delta = (tToNs - tFromNs).coerceIn(-50_000_000L, 600_000_000L)
                qTo = latest
                qFrom = latest - delta
            }
            if (!lookupQuatLocked(qFrom, q1) || !lookupQuatLocked(qTo, q2)) return false
        }

        // q_D = q2* * q1  (transforms world ray from D(tFrom) to D(tTo))
        val qw2 = q2[0]; val qx2 = -q2[1]; val qy2 = -q2[2]; val qz2 = -q2[3]
        val dw = qw2 * q1[0] - qx2 * q1[1] - qy2 * q1[2] - qz2 * q1[3]
        val dx = qw2 * q1[1] + qx2 * q1[0] + qy2 * q1[3] - qz2 * q1[2]
        val dy = qw2 * q1[2] - qx2 * q1[3] + qy2 * q1[0] + qz2 * q1[1]
        val dz = qw2 * q1[3] + qx2 * q1[2] - qy2 * q1[1] + qz2 * q1[0]

        val rD = DoubleArray(9)
        GyroMath.quatToRotMatRowMajor(dw, dx, dy, dz, rD)
        GyroMath.deviceToUprightCameraRotation(rD, displayRotDeg, outRC)
        return true
    }

    /**
     * Forward homography `H_gyro(tFrom -> tTo)` in row-major `DoubleArray(9)` mapping upright
     * Camera UV at `tFrom` to upright Camera UV at `tTo`.
     */
    fun computeForwardHomographyRowMajor(
        tFromNs: Long,
        tToNs: Long,
        displayRotDeg: Int,
        fu: Float,
        fv: Float
    ): DoubleArray? {
        val rC = DoubleArray(9)
        if (!computeRelativeCameraRotation(tFromNs, tToNs, displayRotDeg, rC)) return null
        val h = DoubleArray(9)
        GyroMath.rotationToUvHomographyRowMajor(rC, fu.toDouble(), fv.toDouble(), h)
        return h
    }

    /**
     * Inverse homography `H_gyro^-1(tFrom -> tTo) = K_uv * R_C^T * K_uv^-1` in OpenGL column-major
     * `FloatArray(9)` for direct zero-alloc composition inside `ArRenderer.drawFrame()`.
     */
    fun computeInverseHomographyColMajor(
        tFromNs: Long,
        tToNs: Long,
        displayRotDeg: Int,
        fu: Float,
        fv: Float,
        outColMajor: FloatArray
    ): Boolean {
        val rC = DoubleArray(9)
        if (!computeRelativeCameraRotation(tFromNs, tToNs, displayRotDeg, rC)) return false
        // R_C^-1 = R_C^T
        val rT = doubleArrayOf(
            rC[0], rC[3], rC[6],
            rC[1], rC[4], rC[7],
            rC[2], rC[5], rC[8]
        )
        val hRow = DoubleArray(9)
        GyroMath.rotationToUvHomographyRowMajor(rT, fu.toDouble(), fv.toDouble(), hRow)
        // Row-major -> column-major
        outColMajor[0] = hRow[0].toFloat(); outColMajor[1] = hRow[3].toFloat(); outColMajor[2] = hRow[6].toFloat()
        outColMajor[3] = hRow[1].toFloat(); outColMajor[4] = hRow[4].toFloat(); outColMajor[5] = hRow[7].toFloat()
        outColMajor[6] = hRow[2].toFloat(); outColMajor[7] = hRow[5].toFloat(); outColMajor[8] = hRow[8].toFloat()
        return true
    }
}

/**
 * Android hardware gyroscope listener feeding `GyroRingBuffer` at 200-400 Hz on a dedicated thread.
 */
class GyroTracker(context: Context) : SensorEventListener {
    private val sensorManager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private var imuThread: HandlerThread? = null
    private var activeSensor: Sensor? = null
    private var usingGameRotation = false

    val ring = GyroRingBuffer(1024)

    @Volatile
    var cameraToSensorClockOffsetNs: Long = 0L

    @Volatile
    var focalLengthMm: Float = 4.7f

    @Volatile
    var sensorWidthMm: Float = 6.4f

    @Volatile
    var sensorHeightMm: Float = 4.8f

    fun configureClockSource(isRealtimeBootTime: Boolean) {
        cameraToSensorClockOffsetNs = if (isRealtimeBootTime) {
            0L
        } else {
            SystemClock.elapsedRealtimeNanos() - System.nanoTime()
        }
    }

    fun start() {
        if (imuThread != null) return
        val gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val gameRot = if (gyro == null) sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) else null
        val sensor = gyro ?: gameRot
        if (sensor == null) {
            Log.w(TAG, "No gyroscope or game rotation vector sensor available")
            return
        }
        usingGameRotation = (gyro == null)
        activeSensor = sensor
        ring.reset()

        val thread = HandlerThread("ScreenAR-IMU").apply { start() }
        imuThread = thread
        sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_FASTEST, Handler(thread.looper))
        Log.i(TAG, "Started IMU tracker (${sensor.name}, gameRot=$usingGameRotation)")
    }

    fun stop() {
        val thread = imuThread ?: return
        imuThread = null
        sensorManager.unregisterListener(this)
        thread.quitSafely()
        activeSensor = null
    }

    fun toSensorTimeNs(cameraTimestampNs: Long): Long = cameraTimestampNs + cameraToSensorClockOffsetNs

    override fun onSensorChanged(event: SensorEvent) {
        if (usingGameRotation) {
            val q = FloatArray(4)
            SensorManager.getQuaternionFromVector(q, event.values)
            ring.pushRotationQuaternion(event.timestamp, q[0], q[1], q[2], q[3])
        } else {
            ring.pushGyroSample(event.timestamp, event.values[0], event.values[1], event.values[2])
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    companion object {
        private const val TAG = "ScreenAR-IMU"
    }
}
