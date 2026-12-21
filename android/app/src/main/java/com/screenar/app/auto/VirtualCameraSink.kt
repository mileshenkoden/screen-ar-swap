package com.screenar.app.auto

import android.view.Surface

/**
 * Wave B2: thin adapter for a root/LSPosed virtual-camera bridge (VCAM / DRVCAM / Camera2 loopback).
 *
 * The router's `StreamToVirtualCam` branch only fires when [isAvailable] is true. A concrete root
 * implementation provides a producer [Surface] (e.g. an `ImageReader`/`MediaCodec` input feeding the
 * module's pipe); `ArRenderer.attachVirtualCamSurface()` then renders the exact AR composite into it.
 */
interface VirtualCameraSink {
    fun isAvailable(): Boolean
    fun acquireSurface(width: Int, height: Int): Surface?
    fun release()
}

/** Safe default for non-root phones: never available, never crashes. */
object NoOpVirtualCameraSink : VirtualCameraSink {
    override fun isAvailable(): Boolean = false
    override fun acquireSurface(width: Int, height: Int): Surface? = null
    override fun release() {}
}

/** Single place to swap in a root implementation later. */
object VirtualCameraSinks {
    @Volatile
    var current: VirtualCameraSink = NoOpVirtualCameraSink
}
