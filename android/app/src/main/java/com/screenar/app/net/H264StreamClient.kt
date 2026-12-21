package com.screenar.app.net

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import com.screenar.app.tracking.MarkerSpec
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

data class ServerHello(
    val name: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val markers: List<MarkerSpec>
)

/**
 * Ultra-low-latency TCP H.264 Annex-B receiver + hardware `MediaCodec` decoder directly onto an
 * OpenGL ES `Surface` (`SurfaceTexture`). Handles capability-checked low-latency configuration,
 * SPS/PPS `csd-0`/`csd-1` extraction, leak-free codec fallback, and actionable status reporting.
 */
class H264StreamClient(
    private val outputSurfaceProvider: () -> Surface?,
    private val onHello: (ServerHello) -> Unit,
    private val onStatus: (connected: Boolean, message: String) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null
    @Volatile
    private var activeSocket: Socket? = null
    @Volatile
    var currentTarget: Pair<String, Int>? = null
        private set

    fun connect(host: String, port: Int) {
        if (running.get() && currentTarget == (host to port)) {
            return
        }
        disconnect()
        currentTarget = host to port
        running.set(true)
        workerThread = Thread({ runLoop(host, port) }, "ScreenAR-Stream").apply { start() }
    }

    fun disconnect() {
        running.set(false)
        currentTarget = null
        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }
        activeSocket = null
        workerThread?.interrupt()
        workerThread = null
    }

    private fun runLoop(host: String, port: Int) {
        while (running.get()) {
            var codec: MediaCodec? = null
            var socket: Socket? = null
            try {
                onStatus(false, "Підключення до $host...")
                val s = Socket()
                s.tcpNoDelay = true
                s.receiveBufferSize = 256 * 1024
                s.soTimeout = 10_000
                s.connect(InetSocketAddress(host, port), 3_500)
                socket = s
                activeSocket = s

                val input = DataInputStream(BufferedInputStream(s.getInputStream(), 128 * 1024))
                var videoW = 1648
                var videoH = 1072
                var waitingKeyframe = true
                var spsBytes: ByteArray? = null
                var ppsBytes: ByteArray? = null
                val outInfo = MediaCodec.BufferInfo()

                while (running.get()) {
                    val payloadLen = input.readInt()
                    val pktType = input.readUnsignedByte()
                    val tsMs = input.readInt().toLong() and 0xFFFFFFFFL
                    if (payloadLen <= 0 || payloadLen > 8 * 1024 * 1024) {
                        throw IllegalStateException("Invalid packet length: $payloadLen")
                    }
                    val payload = ByteArray(payloadLen)
                    input.readFully(payload)

                    when (pktType) {
                        0x01 -> {
                            val hello = parseHello(String(payload, Charsets.UTF_8))
                            videoW = hello.width
                            videoH = hello.height
                            onHello(hello)
                            onStatus(true, "Підключено: ${hello.name}")
                            // Wait for 0x02 (or inline SPS/PPS in 0x03) before configuring MediaCodec
                            // so csd-0 and csd-1 are attached cleanly before configure().
                            codec?.let { releaseCodec(it) }
                            codec = null
                            spsBytes = null
                            ppsBytes = null
                            waitingKeyframe = true
                        }

                        0x02 -> {
                            val (sps, pps) = splitAnnexBSpsPps(payload)
                            if (sps != null) spsBytes = sps
                            if (pps != null) ppsBytes = pps
                            if (codec == null) {
                                codec = createDecoderSafe(videoW, videoH, spsBytes, ppsBytes)
                            } else {
                                spsBytes?.let { feedBuffer(codec!!, it, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG, outInfo) }
                                ppsBytes?.let { feedBuffer(codec!!, it, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG, outInfo) }
                            }
                        }

                        0x03, 0x04 -> {
                            val isKey = (pktType == 0x03)
                            if (waitingKeyframe && !isKey) continue

                            if (codec == null) {
                                if (spsBytes == null || ppsBytes == null) {
                                    val (sps, pps) = splitAnnexBSpsPps(payload)
                                    if (sps != null) spsBytes = sps
                                    if (pps != null) ppsBytes = pps
                                }
                                codec = createDecoderSafe(videoW, videoH, spsBytes, ppsBytes)
                            }
                            val dec = codec ?: continue
                            val flags = if (isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            val queued = feedBuffer(dec, payload, tsMs * 1000L, flags, outInfo)
                            if (isKey && queued) {
                                waitingKeyframe = false
                            }
                            drainDecoder(dec, outInfo)
                        }
                    }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    Log.w(TAG, "Stream interrupted: ${e.javaClass.simpleName}: ${e.message}", e)
                    onStatus(false, "Перепідключення (${formatShortError(e)})")
                }
            } finally {
                codec?.let { releaseCodec(it) }
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
                if (activeSocket == socket) activeSocket = null
            }

            if (running.get()) {
                try {
                    Thread.sleep(1_200)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun createDecoderSafe(
        width: Int,
        height: Int,
        sps: ByteArray?,
        pps: ByteArray?
    ): MediaCodec? {
        val surface = outputSurfaceProvider() ?: return null
        val maxInput = maxOf(width * height, 1024 * 1024)

        fun buildFormat(lowLatency: Boolean, codecInfo: MediaCodecInfo?): MediaFormat {
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInput)
            if (sps != null) fmt.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
            if (pps != null) fmt.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
            if (lowLatency) {
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val supported = try {
                        codecInfo?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                            ?.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency) == true
                    } catch (_: Exception) {
                        false
                    }
                    if (supported) {
                        fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                }
            }
            return fmt
        }

        fun tryStart(dec: MediaCodec, fmt: MediaFormat): MediaCodec {
            try {
                dec.configure(fmt, surface, null, 0)
                dec.start()
                return dec
            } catch (t: Throwable) {
                releaseCodec(dec)
                throw t
            }
        }

        var lastError: Throwable? = null

        // Attempt 1: Default hardware decoder with capability-checked low latency
        try {
            val dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            return tryStart(dec, buildFormat(lowLatency = true, codecInfo = dec.codecInfo))
        } catch (t: Throwable) {
            Log.w(TAG, "Default low-latency decoder failed, trying standard format: ${t.message}")
            lastError = t
        }

        // Attempt 2: Default decoder with minimal standard format (no priority / low-latency keys)
        try {
            val dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            return tryStart(dec, buildFormat(lowLatency = false, codecInfo = null))
        } catch (t: Throwable) {
            Log.w(TAG, "Default standard decoder failed, enumerating AVC decoders: ${t.message}")
            lastError = t
        }

        // Attempt 3: Enumerate all regular AVC decoders (including software fallback like c2.android.avc.decoder)
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        for (info in list.codecInfos) {
            if (info.isEncoder) continue
            if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) continue
            try {
                val dec = MediaCodec.createByCodecName(info.name)
                Log.i(TAG, "Trying fallback AVC decoder: ${info.name}")
                return tryStart(dec, buildFormat(lowLatency = false, codecInfo = null))
            } catch (t: Throwable) {
                Log.w(TAG, "Fallback decoder ${info.name} failed: ${t.message}")
                lastError = t
            }
        }

        throw (lastError as? Exception) ?: IllegalStateException("No AVC decoder available", lastError)
    }

    private fun feedBuffer(
        codec: MediaCodec,
        data: ByteArray,
        ptsUs: Long,
        flags: Int,
        outInfo: MediaCodec.BufferInfo
    ): Boolean {
        var inIdx = codec.dequeueInputBuffer(8_000)
        if (inIdx < 0) {
            drainDecoder(codec, outInfo)
            inIdx = codec.dequeueInputBuffer(8_000)
        }
        if (inIdx < 0) return false

        val buf: ByteBuffer = codec.getInputBuffer(inIdx) ?: return false
        if (data.size > buf.capacity()) {
            Log.w(TAG, "Frame too large (${data.size} > ${buf.capacity()}), skipping")
            codec.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
            return false
        }
        buf.clear()
        buf.put(data, 0, data.size)
        codec.queueInputBuffer(inIdx, 0, data.size, ptsUs, flags)
        return true
    }

    private fun drainDecoder(codec: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val outIdx = codec.dequeueOutputBuffer(info, 0)
            when {
                outIdx >= 0 -> codec.releaseOutputBuffer(outIdx, true)
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> continue
                else -> break
            }
        }
    }

    private fun releaseCodec(codec: MediaCodec) {
        try {
            codec.stop()
        } catch (_: Exception) {
        }
        try {
            codec.release()
        } catch (_: Exception) {
        }
    }

    private fun parseHello(jsonStr: String): ServerHello {
        val root = JSONObject(jsonStr)
        val markers = ArrayList<MarkerSpec>(4)
        val arr = root.optJSONArray("markers")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val m = arr.getJSONObject(i)
                markers.add(
                    MarkerSpec(
                        id = m.getInt("id"),
                        x0 = m.getDouble("x0").toFloat(),
                        y0 = m.getDouble("y0").toFloat(),
                        x1 = m.getDouble("x1").toFloat(),
                        y1 = m.getDouble("y1").toFloat()
                    )
                )
            }
        }
        return ServerHello(
            name = root.optString("name", "Mac"),
            width = root.optInt("width", 1648),
            height = root.optInt("height", 1072),
            fps = root.optInt("fps", 60),
            markers = markers
        )
    }

    companion object {
        private const val TAG = "ScreenAR-Stream"

        /**
         * Splits an Annex-B H.264 byte buffer (`00 00 00 01` or `00 00 01` start codes)
         * and extracts the first SPS (NAL type 7 -> csd-0) and PPS (NAL type 8 -> csd-1),
         * each prefixed with its Annex-B start code.
         */
        internal fun splitAnnexBSpsPps(data: ByteArray): Pair<ByteArray?, ByteArray?> {
            val starts = ArrayList<Int>(4)
            var i = 0
            while (i + 3 < data.size) {
                if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                    if (data[i + 2].toInt() == 0 && i + 3 < data.size && data[i + 3].toInt() == 1) {
                        starts.add(i)
                        i += 4
                        continue
                    } else if (data[i + 2].toInt() == 1) {
                        starts.add(i)
                        i += 3
                        continue
                    }
                }
                i++
            }
            if (starts.isEmpty()) return null to null

            var sps: ByteArray? = null
            var pps: ByteArray? = null
            for (idx in starts.indices) {
                val start = starts[idx]
                val end = if (idx + 1 < starts.size) starts[idx + 1] else data.size
                val scLen = if (start + 3 < end && data[start + 2].toInt() == 0 && data[start + 3].toInt() == 1) 4 else 3
                if (start + scLen >= end) continue
                val nalType = data[start + scLen].toInt() and 0x1F
                if (nalType == 7 && sps == null) {
                    sps = data.copyOfRange(start, end)
                } else if (nalType == 8 && pps == null) {
                    pps = data.copyOfRange(start, end)
                }
            }
            return sps to pps
        }

        internal fun formatShortError(e: Throwable): String = when (e) {
            is SocketTimeoutException -> "таймаут"
            is ConnectException -> "немає з'єднання"
            is UnknownHostException -> "невідомий хост"
            is MediaCodec.CodecException -> "кодек ${e.errorCode}"
            else -> {
                val name = e.javaClass.simpleName.ifBlank { "Error" }
                val detail = e.message?.take(28)?.trim()
                if (detail.isNullOrBlank()) name else "$name: $detail"
            }
        }
    }
}
