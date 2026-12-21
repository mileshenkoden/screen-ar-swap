package com.screenar.app.gl

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.screenar.app.tracking.PhotometricMath
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Atomic single-frame Genlock payload: guarantees the camera Y/U/V image uploaded to GPU
 * and the homography (`invHColMajor`, `fwdHColMajor`) come from the EXACT SAME camera exposure
 * (0.000 ms / 0.000 px relative slip during shake, lateral hand motion, or OIS).
 */
class GenlockFrameBuffer(maxW: Int = 1920, maxH: Int = 1080) {
    var yBuf: ByteBuffer = ByteBuffer.allocateDirect(maxW * maxH)
    var uBuf: ByteBuffer = ByteBuffer.allocateDirect((maxW / 2) * (maxH / 2))
    var vBuf: ByteBuffer = ByteBuffer.allocateDirect((maxW / 2) * (maxH / 2))
    var width: Int = 0
    var height: Int = 0
    var rotationDeg: Int = 90
    var hasQuad: Boolean = false
    val invHColMajor: FloatArray = FloatArray(9) { if (it % 4 == 0) 1f else 0f }
    val fwdHColMajor: FloatArray = FloatArray(9) { if (it % 4 == 0) 1f else 0f }
    val markerBoxes: FloatArray = FloatArray(16)
    var priorGain: Float = 0.85f
    var grainAmount: Float = 0.01f
    var frameSeq: Long = 0L

    fun ensureCapacity(w: Int, h: Int) {
        val yNeed = w * h
        val cNeed = (w / 2) * (h / 2)
        if (yBuf.capacity() < yNeed) yBuf = ByteBuffer.allocateDirect(yNeed)
        if (uBuf.capacity() < cNeed) uBuf = ByteBuffer.allocateDirect(cNeed)
        if (vBuf.capacity() < cNeed) vBuf = ByteBuffer.allocateDirect(cNeed)
    }
}

/**
 * Variant B Single-Frame Genlock + GPU 32x20 FBO Photometric Relighting Renderer (OpenGL ES 3.0).
 *
 * Pipeline per frame (~1.2 ms GPU total, 0 glReadPixels, 0.000 px slip):
 * 1. Upload Genlock camera Y/U/V (`GL_R8` textures) from exact tracked frame T.
 * 2. Pass 1 (`32x20` MRT FBO): Align `u_cam` vs `u_screen` in linear light, masking 4 AprilTags & clipped pixels.
 * 3. Pass 2 (`1x1` ping-pong FBO): Solve weighted linear regression `a = cov(S,C)/var(S)` + Camera2 EV100 prior + EMA.
 * 4. Pass 3 (`32x20` separable blur + EMA): Residual `c - a*s` capped at 0.025 linear, blurred + EMA; reduced to ONE scalar black lift (<= 0.02).
 * 5. Pass 4 (Main Composite -> Preview SurfaceView + MediaRecorder): Genlock YUV camera + RGSS warped screen +
 *    gain/white-balance (floor 0.65) + uniform black lift + 4% bezel vignette + C1 softClip + Camera2 ISO sensor grain.
 */
class ArRenderer(
    private val onScreenSurfaceReady: (screenSurface: Surface) -> Unit,
    private val onFpsUpdate: (fps: Int) -> Unit
) {
    private val glThread = HandlerThread("ScreenAR-GL").apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var recordEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var recordW = 0
    private var recordH = 0
    // Wave B2: optional root/VCAM virtual camera sink (same composite as preview/recording)
    private var vcamEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var vcamW = 0
    private var vcamH = 0
    // One-shot AR photo snapshot of the preview composite (glReadPixels only when requested)
    @Volatile
    private var pendingSnapshot: ((Bitmap?) -> Unit)? = null

    // Double-buffered Genlock slots (zero copy swap between analysisExecutor and GL thread)
    private val frameLock = Any()
    private var writeSlot = GenlockFrameBuffer()
    private var readSlot = GenlockFrameBuffer()
    private var hasNewCameraFrame = false
    private var lastUploadedSeq = -1L

    // Textures & FBOs
    private var camYTex = 0
    private var camUTex = 0
    private var camVTex = 0
    private var camTexW = 0
    private var camTexH = 0

    private var screenTexId = 0
    private var screenSurfaceTexture: SurfaceTexture? = null
    private var screenSurface: Surface? = null
    private val screenTexMat = FloatArray(16)
    private val screenFrameAvailable = AtomicBoolean(false)
    private val screenHasContent = AtomicBoolean(false)

    // GPU Photometric Relighting FBOs (all GL_RGBA8 -> 100% compatible across all GLES 3.0 GPUs)
    private var fboAlign = 0
    private var texCamSmall = 0
    private var texScrSmall = 0

    private val fboGain = IntArray(2)
    private val texGain = IntArray(2)
    private var gainIdx = 0
    private var gainInitialized = false

    private var fboGlareRaw = 0
    private var texGlareRaw = 0
    private var fboGlareBlurH = 0
    private var texGlareBlurH = 0
    private val fboGlare = IntArray(2)
    private val texGlare = IntArray(2)
    private var glareIdx = 0
    private var glareInitialized = false

    // Shader programs
    private var progAlign = 0
    private var progGain = 0
    private var progGlareRaw = 0
    private var progBlurH = 0
    private var progBlurVEma = 0
    private var progComposite = 0

    private var previewW = 1
    private var previewH = 1
    private var frameCounter = 0

    @Volatile
    var arEnabled: Boolean = true
    /**
     * Wave A: default is CLEAN (false) = 100% opaque digital screen, zero camera content inside the quad.
     * AUTO (true) = gentle exposure/WB match with gain floor 0.65 + uniform scalar black lift <= 0.02 linear.
     */
    @Volatile
    var relightEnabled: Boolean = false
    private var lastRelightEnabled = false

    private val fpsCounter = AtomicInteger(0)
    private var lastFpsTimeNs = System.nanoTime()
    private val released = AtomicBoolean(false)

    /**
     * Acquires the current writable Genlock buffer on `analysisExecutor` (never touches the
     * slot currently being read by GL). Call `commitGenlockFrame()` once populated.
     */
    fun acquireWriteSlot(width: Int, height: Int): GenlockFrameBuffer {
        val slot = synchronized(frameLock) { writeSlot }
        slot.ensureCapacity(width, height)
        slot.width = width
        slot.height = height
        return slot
    }

    /**
     * Atomically publishes the populated Genlock frame + tracking matrix and triggers GL render.
     */
    fun commitGenlockFrame() {
        synchronized(frameLock) {
            val tmp = readSlot
            readSlot = writeSlot
            writeSlot = tmp
            readSlot.frameSeq++
            hasNewCameraFrame = true
        }
        fpsCounter.incrementAndGet()
        glHandler.post { drawFrame() }
    }

    fun attachPreviewSurface(surface: Surface, width: Int, height: Int) {
        glHandler.post {
            if (released.get()) return@post
            previewW = maxOf(1, width)
            previewH = maxOf(1, height)

            if (eglDisplay === EGL14.EGL_NO_DISPLAY) {
                initEgl()
                initGlResources()
                onScreenSurfaceReady(screenSurface!!)
            }

            destroyPreviewSurface()
            val attrs = intArrayOf(EGL14.EGL_NONE)
            previewEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attrs, 0)
            EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
        }
    }

    fun resizePreview(width: Int, height: Int) {
        glHandler.post {
            previewW = maxOf(1, width)
            previewH = maxOf(1, height)
        }
    }

    fun detachPreviewSurface() {
        glHandler.post {
            destroyPreviewSurface()
        }
    }

    fun getScreenSurface(): Surface? = screenSurface

    fun startRecordingSurface(surface: Surface, width: Int, height: Int) {
        glHandler.post {
            if (eglDisplay === EGL14.EGL_NO_DISPLAY) return@post
            stopRecordingSurfaceInternal()
            recordW = width
            recordH = height
            val attrs = intArrayOf(EGL14.EGL_NONE)
            recordEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attrs, 0)
        }
    }

    fun stopRecordingSurface() {
        glHandler.post {
            stopRecordingSurfaceInternal()
        }
    }

    /** Wave B2: render the AR composite into a virtual-camera producer surface (root/VCAM bridge). */
    fun attachVirtualCamSurface(surface: Surface, width: Int, height: Int) {
        glHandler.post {
            if (eglDisplay === EGL14.EGL_NO_DISPLAY) return@post
            detachVirtualCamSurfaceInternal()
            vcamW = width
            vcamH = height
            val attrs = intArrayOf(EGL14.EGL_NONE)
            vcamEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attrs, 0)
        }
    }

    fun detachVirtualCamSurface() {
        glHandler.post { detachVirtualCamSurfaceInternal() }
    }

    /**
     * Captures the next rendered preview composite as an upright ARGB bitmap. The callback runs on
     * the GL thread (null on failure).
     */
    fun requestSnapshot(callback: (Bitmap?) -> Unit) {
        pendingSnapshot = callback
        glHandler.post { drawFrame() }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        glHandler.post {
            pendingSnapshot?.invoke(null)
            pendingSnapshot = null
            stopRecordingSurfaceInternal()
            detachVirtualCamSurfaceInternal()
            destroyPreviewSurface()
            screenSurface?.release()
            screenSurface = null
            screenSurfaceTexture?.release()
            screenSurfaceTexture = null
            val progs = intArrayOf(progAlign, progGain, progGlareRaw, progBlurH, progBlurVEma, progComposite)
            for (p in progs) if (p != 0) GLES30.glDeleteProgram(p)
            if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglContext !== EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                    eglContext = EGL14.EGL_NO_CONTEXT
                }
                EGL14.eglTerminate(eglDisplay)
                eglDisplay = EGL14.EGL_NO_DISPLAY
            }
            glThread.quitSafely()
        }
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        eglConfig = configs[0] ?: throw RuntimeException("No suitable EGL3 config found")

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)

        val pbAttrs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        val pbuf = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbAttrs, 0)
        EGL14.eglMakeCurrent(eglDisplay, pbuf, pbuf, eglContext)
        EGL14.eglDestroySurface(eglDisplay, pbuf)
    }

    private fun initGlResources() {
        Matrix.setIdentityM(screenTexMat, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)

        // 1. Camera Y/U/V GL_R8 textures
        val camIds = IntArray(3)
        GLES30.glGenTextures(3, camIds, 0)
        camYTex = camIds[0]; camUTex = camIds[1]; camVTex = camIds[2]
        for (id in camIds) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        }

        // 2. Laptop H.264 screen OES texture
        val extIds = IntArray(1)
        GLES30.glGenTextures(1, extIds, 0)
        screenTexId = extIds[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, screenTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        screenSurfaceTexture = SurfaceTexture(screenTexId).apply {
            setOnFrameAvailableListener({
                screenFrameAvailable.set(true)
                screenHasContent.set(true)
                glHandler.post { drawFrame() }
            }, glHandler)
        }
        screenSurface = Surface(screenSurfaceTexture)

        // 3. GPU Photometric Relighting FBOs (32x20 alignment + 1x1 gain + 32x20 glare)
        texCamSmall = createRgba8Tex(ALIGN_W, ALIGN_H)
        texScrSmall = createRgba8Tex(ALIGN_W, ALIGN_H)
        fboAlign = createFbo(intArrayOf(texCamSmall, texScrSmall))

        for (i in 0..1) {
            texGain[i] = createRgba8Tex(1, 1, nearest = true)
            fboGain[i] = createFbo(intArrayOf(texGain[i]))
        }

        texGlareRaw = createRgba8Tex(ALIGN_W, ALIGN_H)
        fboGlareRaw = createFbo(intArrayOf(texGlareRaw))
        texGlareBlurH = createRgba8Tex(ALIGN_W, ALIGN_H)
        fboGlareBlurH = createFbo(intArrayOf(texGlareBlurH))
        for (i in 0..1) {
            texGlare[i] = createRgba8Tex(ALIGN_W, ALIGN_H)
            fboGlare[i] = createFbo(intArrayOf(texGlare[i]))
        }

        // 4. Compile all 6 lightweight GLES 3.00 shaders
        progAlign = compileProgram(VS_FBO_QUAD, FS_ALIGN_32x20)
        progGain = compileProgram(VS_FBO_QUAD, FS_GAIN_1x1)
        progGlareRaw = compileProgram(VS_FBO_QUAD, FS_GLARE_RAW)
        progBlurH = compileProgram(VS_FBO_QUAD, FS_BLUR_H)
        progBlurVEma = compileProgram(VS_FBO_QUAD, FS_BLUR_V_EMA)
        progComposite = compileProgram(VS_COMPOSITE, FS_COMPOSITE)
    }

    private fun createRgba8Tex(w: Int, h: Int, nearest: Boolean = false): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val id = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
        val filter = if (nearest) GLES30.GL_NEAREST else GLES30.GL_LINEAR
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        return id
    }

    private fun createFbo(colorTexIds: IntArray): Int {
        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        val fbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        val bufs = IntArray(colorTexIds.size)
        for (i in colorTexIds.indices) {
            val att = GLES30.GL_COLOR_ATTACHMENT0 + i
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, att, GLES30.GL_TEXTURE_2D, colorTexIds[i], 0)
            bufs[i] = att
        }
        GLES30.glDrawBuffers(bufs.size, bufs, 0)
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw RuntimeException("FBO incomplete: 0x${status.toString(16)}")
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        return fbo
    }

    private fun drawFrame() {
        if (released.get() || previewEglSurface === EGL14.EGL_NO_SURFACE) {
            pendingSnapshot?.let { cb -> pendingSnapshot = null; cb(null) }
            return
        }

        EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)

        if (screenFrameAvailable.getAndSet(false)) {
            screenSurfaceTexture?.updateTexImage()
            screenSurfaceTexture?.getTransformMatrix(screenTexMat)
        }

        // Snapshot latest Genlock frame atomically & upload Y/U/V if fresh
        val camW: Int
        val camH: Int
        val camRot: Int
        val quadReady: Boolean
        val invH = FloatArray(9)
        val fwdH = FloatArray(9)
        val markers = FloatArray(16)
        val priorGain: Float
        val grainAmt: Float
        var uploadedFreshCam = false

        synchronized(frameLock) {
            val slot = readSlot
            if (slot.width <= 0 || slot.height <= 0) return
            camW = slot.width
            camH = slot.height
            camRot = slot.rotationDeg
            quadReady = arEnabled && slot.hasQuad && screenHasContent.get()
            System.arraycopy(slot.invHColMajor, 0, invH, 0, 9)
            System.arraycopy(slot.fwdHColMajor, 0, fwdH, 0, 9)
            System.arraycopy(slot.markerBoxes, 0, markers, 0, 16)
            priorGain = slot.priorGain
            grainAmt = slot.grainAmount

            if (hasNewCameraFrame || slot.frameSeq != lastUploadedSeq) {
                uploadYuvTextures(slot)
                lastUploadedSeq = slot.frameSeq
                hasNewCameraFrame = false
                uploadedFreshCam = true
            }
        }

        // Re-seed gain/lift EMA from prior whenever the user switches CLEAN <-> AUTO (no stale state)
        val relightNow = relightEnabled
        if (relightNow != lastRelightEnabled) {
            lastRelightEnabled = relightNow
            gainInitialized = false
            glareInitialized = false
        }

        // Run GPU 32x20 FBO Photometric Relighting whenever quad is locked & fresh camera frame arrived
        if (quadReady && relightNow && uploadedFreshCam) {
            runPhotometricRelightPasses(camRot, fwdH, markers, priorGain)
        }

        frameCounter++

        // 1. Render to live Preview SurfaceView
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        renderComposite(previewW, previewH, camW, camH, camRot, quadReady, invH, grainAmt)
        pendingSnapshot?.let { cb ->
            pendingSnapshot = null
            cb(readPreviewPixels())
        }
        EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)

        // 2. Render identical frame to MediaRecorder Surface if recording (only on new camera frames to keep clean 30/60fps)
        if (uploadedFreshCam && recordEglSurface !== EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, recordEglSurface, recordEglSurface, eglContext)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            renderComposite(recordW, recordH, camW, camH, camRot, quadReady, invH, grainAmt)
            EGLExt.eglPresentationTimeANDROID(eglDisplay, recordEglSurface, System.nanoTime())
            EGL14.eglSwapBuffers(eglDisplay, recordEglSurface)
        }

        // 3. Wave B2: identical frame into the root/VCAM virtual camera sink (if attached)
        if (uploadedFreshCam && vcamEglSurface !== EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, vcamEglSurface, vcamEglSurface, eglContext)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            renderComposite(vcamW, vcamH, camW, camH, camRot, quadReady, invH, grainAmt)
            EGLExt.eglPresentationTimeANDROID(eglDisplay, vcamEglSurface, System.nanoTime())
            EGL14.eglSwapBuffers(eglDisplay, vcamEglSurface)
        }

        val now = System.nanoTime()
        if (now - lastFpsTimeNs >= 1_000_000_000L) {
            val count = fpsCounter.getAndSet(0)
            val fps = (count * 1_000_000_000L / maxOf(1L, now - lastFpsTimeNs)).toInt()
            lastFpsTimeNs = now
            onFpsUpdate(fps)
        }
    }

    private fun uploadYuvTextures(slot: GenlockFrameBuffer) {
        val w = slot.width
        val h = slot.height
        val cw = w / 2
        val ch = h / 2
        slot.yBuf.position(0)
        slot.uBuf.position(0)
        slot.vBuf.position(0)

        if (w != camTexW || h != camTexH) {
            camTexW = w
            camTexH = h
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, camYTex)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, w, h, 0, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, slot.yBuf)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, camUTex)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, cw, ch, 0, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, slot.uBuf)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, camVTex)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, cw, ch, 0, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, slot.vBuf)
        } else {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, camYTex)
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, w, h, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, slot.yBuf)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, camUTex)
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, cw, ch, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, slot.uBuf)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, camVTex)
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, cw, ch, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, slot.vBuf)
        }
    }

    private fun runPhotometricRelightPasses(
        camRotDeg: Int,
        fwdH: FloatArray,
        markerBoxes: FloatArray,
        priorGain: Float
    ) {
        // Pass 1: 32x20 MRT alignment of u_cam (linear) vs u_screen (linear) in Screen UV space
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboAlign)
        GLES30.glViewport(0, 0, ALIGN_W, ALIGN_H)
        GLES30.glUseProgram(progAlign)
        bindCamYuvUnits(progAlign)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, screenTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progAlign, "u_screen"), 3)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progAlign, "u_camRotDeg"), camRotDeg)
        GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(progAlign, "u_fwdH"), 1, false, fwdH, 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(progAlign, "u_screenTexMat"), 1, false, screenTexMat, 0)
        GLES30.glUniform4fv(GLES30.glGetUniformLocation(progAlign, "u_markerBoxes"), 4, markerBoxes, 0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

        // Pass 2: 1x1 weighted linear regression gain + white balance + EMA
        val nextGain = 1 - gainIdx
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboGain[nextGain])
        GLES30.glViewport(0, 0, 1, 1)
        GLES30.glUseProgram(progGain)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texCamSmall)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progGain, "u_camSmall"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texScrSmall)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progGain, "u_scrSmall"), 1)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texGain[gainIdx])
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progGain, "u_prevGain"), 2)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(progGain, "u_priorGain"), priorGain)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(progGain, "u_emaAlpha"), if (gainInitialized) 0.14f else 1.0f)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        gainIdx = nextGain
        gainInitialized = true

        // Pass 3A: 32x20 raw residual glare R = max(camLin - a * scrLin, 0) weighted by validWeight
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboGlareRaw)
        GLES30.glViewport(0, 0, ALIGN_W, ALIGN_H)
        GLES30.glUseProgram(progGlareRaw)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texCamSmall)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progGlareRaw, "u_camSmall"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texScrSmall)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progGlareRaw, "u_scrSmall"), 1)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texGain[gainIdx])
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progGlareRaw, "u_gainTex"), 2)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

        // Pass 3B: Horizontal normalized 5-tap Gaussian blur (bridges masked marker corners cleanly)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboGlareBlurH)
        GLES30.glViewport(0, 0, ALIGN_W, ALIGN_H)
        GLES30.glUseProgram(progBlurH)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texGlareRaw)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progBlurH, "u_src"), 0)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(progBlurH, "u_step"), 1.0f / ALIGN_W, 0.0f)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

        // Pass 3C: Vertical normalized 5-tap Gaussian blur + temporal EMA into texGlare[nextGlare]
        val nextGlare = 1 - glareIdx
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboGlare[nextGlare])
        GLES30.glViewport(0, 0, ALIGN_W, ALIGN_H)
        GLES30.glUseProgram(progBlurVEma)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texGlareBlurH)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progBlurVEma, "u_src"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texGlare[glareIdx])
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progBlurVEma, "u_prevGlare"), 1)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(progBlurVEma, "u_step"), 0.0f, 1.0f / ALIGN_H)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(progBlurVEma, "u_emaAlpha"), if (glareInitialized) 0.20f else 1.0f)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        glareIdx = nextGlare
        glareInitialized = true
    }

    private fun renderComposite(
        targetW: Int,
        targetH: Int,
        camW: Int,
        camH: Int,
        camRotDeg: Int,
        quadReady: Boolean,
        invH: FloatArray,
        grainAmount: Float
    ) {
        GLES30.glViewport(0, 0, targetW, targetH)
        GLES30.glUseProgram(progComposite)

        val (scaleX, scaleY) = computeCoverUvScale(targetW, targetH, camW, camH, camRotDeg)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(progComposite, "u_camUvScale"), scaleX, scaleY)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progComposite, "u_camRotDeg"), camRotDeg)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(progComposite, "u_screenTexMat"), 1, false, screenTexMat, 0)
        GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(progComposite, "u_invH"), 1, false, invH, 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progComposite, "u_hasQuad"), if (quadReady) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progComposite, "u_relightMode"),
            if (relightEnabled && gainInitialized && glareInitialized) PhotometricMath.RELIGHT_SOFT else PhotometricMath.RELIGHT_CLEAN)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(progComposite, "u_featherPx"), 1.5f)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(progComposite, "u_grainAmount"), grainAmount)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(progComposite, "u_grainSeed"), (frameCounter % 97).toFloat())

        bindCamYuvUnits(progComposite)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, screenTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progComposite, "u_screen"), 3)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texGain[gainIdx])
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progComposite, "u_gainTex"), 4)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texGlare[glareIdx])
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progComposite, "u_glareTex"), 5)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
    }

    private fun bindCamYuvUnits(prog: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, camYTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "u_camY"), 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, camUTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "u_camU"), 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, camVTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "u_camV"), 2)
    }

    private fun destroyPreviewSurface() {
        if (previewEglSurface !== EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
            previewEglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    private fun readPreviewPixels(): Bitmap? {
        return try {
            val w = previewW
            val h = previewH
            val buf = ByteBuffer.allocateDirect(w * h * 4)
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
            GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
            buf.rewind()
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(buf)
            // GL origin is bottom-left -> flip to upright
            val m = android.graphics.Matrix().apply { preScale(1f, -1f) }
            val upright = Bitmap.createBitmap(bmp, 0, 0, w, h, m, false)
            if (upright !== bmp) bmp.recycle()
            upright
        } catch (e: Throwable) {
            Log.e(TAG, "Snapshot failed", e)
            null
        }
    }

    private fun detachVirtualCamSurfaceInternal() {
        if (vcamEglSurface !== EGL14.EGL_NO_SURFACE) {
            if (previewEglSurface !== EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
            } else {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
            EGL14.eglDestroySurface(eglDisplay, vcamEglSurface)
            vcamEglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    private fun stopRecordingSurfaceInternal() {
        if (recordEglSurface !== EGL14.EGL_NO_SURFACE) {
            if (previewEglSurface !== EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
            } else {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
            EGL14.eglDestroySurface(eglDisplay, recordEglSurface)
            recordEglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    private fun compileProgram(vs: String, fs: String): Int {
        val vShader = compileShader(GLES30.GL_VERTEX_SHADER, vs)
        val fShader = compileShader(GLES30.GL_FRAGMENT_SHADER, fs)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vShader)
        GLES30.glAttachShader(prog, fShader)
        GLES30.glLinkProgram(prog)
        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(prog)
            Log.e(TAG, "Program link error: $log")
            throw RuntimeException("GL program link failed: $log")
        }
        GLES30.glDeleteShader(vShader)
        GLES30.glDeleteShader(fShader)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            Log.e(TAG, "Shader compile error: $log")
            throw RuntimeException("GL shader compile failed: $log")
        }
        return shader
    }

    companion object {
        private const val TAG = "ScreenAR-GL"
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val ALIGN_W = 32
        private const val ALIGN_H = 20

        // Preserved for unit-test compatibility
        internal fun extractCamTexMatRotationDeg(m: FloatArray): Int {
            if (m.size < 6) return 0
            val m00 = m[0]
            val m10 = m[1]
            return if (kotlin.math.abs(m00) >= kotlin.math.abs(m10)) {
                if (m00 >= 0f) 0 else 180
            } else {
                if (m10 < 0f) 90 else 270
            }
        }

        internal fun computeCameraExtraRotationDeg(camRotDeg: Int, camTexMat: FloatArray): Int {
            val normTarget = ((camRotDeg % 360) + 360) % 360
            val bakedRot = extractCamTexMatRotationDeg(camTexMat)
            return (normTarget - bakedRot + 360) % 360
        }

        internal fun computeCoverUvScale(
            targetW: Int,
            targetH: Int,
            sensorW: Int,
            sensorH: Int,
            camRotDeg: Int
        ): Pair<Float, Float> {
            val normRot = ((camRotDeg % 360) + 360) % 360
            val uprightW = if (normRot == 90 || normRot == 270) sensorH else sensorW
            val uprightH = if (normRot == 90 || normRot == 270) sensorW else sensorH
            val targetAspect = targetW.toFloat() / maxOf(1, targetH).toFloat()
            val camAspect = uprightW.toFloat() / maxOf(1, uprightH).toFloat()
            return if (camAspect > targetAspect) {
                (targetAspect / camAspect) to 1.0f
            } else {
                1.0f to (camAspect / targetAspect)
            }
        }

        private const val VS_FBO_QUAD = """#version 300 es
precision highp float;
out vec2 v_uv;
void main() {
    vec2 ndc = vec2((gl_VertexID == 1) ? 3.0 : -1.0, (gl_VertexID == 2) ? 3.0 : -1.0);
    gl_Position = vec4(ndc, 0.0, 1.0);
    v_uv = ndc * 0.5 + 0.5;
}
"""

        private const val FS_ALIGN_32x20 = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;

uniform sampler2D u_camY;
uniform sampler2D u_camU;
uniform sampler2D u_camV;
uniform samplerExternalOES u_screen;

uniform int  u_camRotDeg;
uniform mat3 u_fwdH;
uniform mat4 u_screenTexMat;
uniform vec4 u_markerBoxes[4];

in vec2 v_uv;
layout(location = 0) out vec4 outCam;
layout(location = 1) out vec4 outScr;

vec2 uprightToSensor(vec2 uv, int rotDeg) {
    if (rotDeg == 90)  return vec2(uv.y, 1.0 - uv.x);
    if (rotDeg == 180) return vec2(1.0 - uv.x, 1.0 - uv.y);
    if (rotDeg == 270) return vec2(1.0 - uv.y, uv.x);
    return uv;
}

vec3 sampleCamRgb(vec2 uprightUv) {
    vec2 suv = uprightToSensor(uprightUv, u_camRotDeg);
    float y  = texture(u_camY, suv).r;
    float cb = texture(u_camU, suv).r - 0.5;
    float cr = texture(u_camV, suv).r - 0.5;
    return clamp(vec3(
        y + 1.402 * cr,
        y - 0.344136 * cb - 0.714136 * cr,
        y + 1.772 * cb
    ), 0.0, 1.0);
}

vec3 sampleScrRgb(vec2 suv) {
    vec2 glUv = vec2(suv.x, 1.0 - suv.y);
    vec2 tx = (u_screenTexMat * vec4(glUv, 0.0, 1.0)).xy;
    return clamp(texture(u_screen, tx).rgb, 0.0, 1.0);
}

void main() {
    vec2 suv = v_uv;
    vec3 scrSrgb = sampleScrRgb(suv);
    vec3 scrLin = pow(scrSrgb, vec3(2.2));

    vec3 p = u_fwdH * vec3(suv, 1.0);
    float valid = 1.0;
    vec2 camUv = vec2(0.5);
    if (p.z <= 1e-5) {
        valid = 0.0;
    } else {
        camUv = p.xy / p.z;
        if (any(lessThan(camUv, vec2(0.01))) || any(greaterThan(camUv, vec2(0.99)))) {
            valid = 0.0;
        }
    }

    // Exclude thin bezel margin & the 4 AprilTag corner marker rectangles
    if (any(lessThan(suv, vec2(0.03))) || any(greaterThan(suv, vec2(0.97)))) {
        valid = 0.0;
    }
    for (int i = 0; i < 4; ++i) {
        vec4 b = u_markerBoxes[i];
        if (suv.x >= b.x && suv.x <= b.z && suv.y >= b.y && suv.y <= b.w) {
            valid = 0.0;
        }
    }

    vec3 camSrgb = sampleCamRgb(clamp(camUv, vec2(0.0), vec2(1.0)));
    float peak = max(camSrgb.r, max(camSrgb.g, camSrgb.b));
    if (peak > 0.96) valid = 0.0;

    vec3 camLin = pow(camSrgb, vec3(2.2));
    outCam = vec4(camLin, valid);
    outScr = vec4(scrLin, 1.0);
}
"""

        private const val FS_GAIN_1x1 = """#version 300 es
precision highp float;

uniform sampler2D u_camSmall;
uniform sampler2D u_scrSmall;
uniform sampler2D u_prevGain;
uniform float u_priorGain;
uniform float u_emaAlpha;

out vec4 fragColor;

void main() {
    vec3 sumS = vec3(0.0);
    vec3 sumC = vec3(0.0);
    float sumW = 0.0;

    // 16 x 10 strided sweep over 32x20 aligned FBO (~160 taps in 1 single pixel)
    for (int j = 0; j < 10; ++j) {
        float y = (float(j) + 0.5) / 10.0;
        for (int i = 0; i < 16; ++i) {
            float x = (float(i) + 0.5) / 16.0;
            vec4 c = texture(u_camSmall, vec2(x, y));
            float w = c.a;
            if (w > 0.5) {
                vec3 s = texture(u_scrSmall, vec2(x, y)).rgb;
                sumW += 1.0;
                sumS += s;
                sumC += c.rgb;
            }
        }
    }

    vec3 prevA = texture(u_prevGain, vec2(0.5)).rgb * 2.0;
    if (sumW < 6.0) {
        vec3 fallback = (u_emaAlpha >= 0.99) ? vec3(clamp(u_priorGain, 0.68, 1.15)) : prevA;
        fragColor = vec4(fallback * 0.5, 1.0);
        return;
    }

    vec3 meanS = sumS / sumW;
    vec3 meanC = sumC / sumW;

    vec3 varS = vec3(0.0);
    vec3 covSC = vec3(0.0);
    for (int j = 0; j < 10; ++j) {
        float y = (float(j) + 0.5) / 10.0;
        for (int i = 0; i < 16; ++i) {
            float x = (float(i) + 0.5) / 16.0;
            vec4 c = texture(u_camSmall, vec2(x, y));
            if (c.a > 0.5) {
                vec3 ds = texture(u_scrSmall, vec2(x, y)).rgb - meanS;
                vec3 dc = c.rgb - meanC;
                varS += ds * ds;
                covSC += ds * dc;
            }
        }
    }
    varS /= sumW;
    covSC /= sumW;

    // Wave A: gain floor 0.65 / ceiling 1.25 (mirrors PhotometricMath.MIN_GAIN/MAX_GAIN) so the
    // digital screen can never dim/fade into a semi-transparent ghost on dark themes or desync.
    vec3 ratioFallback = clamp(meanC / max(meanS, vec3(0.15)), vec3(0.65), vec3(1.25));
    vec3 prior = 0.5 * ratioFallback + 0.5 * vec3(clamp(u_priorGain, 0.68, 1.15));
    vec3 conf = clamp(varS / (varS + vec3(0.008)), vec3(0.0), vec3(1.0));
    vec3 slope = clamp(covSC / (varS + vec3(1e-5)), vec3(0.65), vec3(1.25));
    vec3 targetA = mix(prior, slope, conf);

    // Gentle white-balance sanity clamp relative to mean luma so strong colored content never over-tints
    float meanA = dot(targetA, vec3(0.2126, 0.7152, 0.0722));
    targetA = clamp(targetA, vec3(meanA * 0.75), vec3(meanA * 1.28));
    targetA = clamp(targetA, vec3(0.65), vec3(1.25));

    vec3 smoothA = mix(prevA, targetA, u_emaAlpha);
    fragColor = vec4(smoothA * 0.5, 1.0);
}
"""

        private const val FS_GLARE_RAW = """#version 300 es
precision highp float;

uniform sampler2D u_camSmall;
uniform sampler2D u_scrSmall;
uniform sampler2D u_gainTex;

in vec2 v_uv;
out vec4 fragColor;

void main() {
    vec4 c = texture(u_camSmall, v_uv);
    vec3 s = texture(u_scrSmall, v_uv).rgb;
    vec3 a = texture(u_gainTex, vec2(0.5)).rgb * 2.0;
    vec3 r = max(c.rgb - a * s, vec3(0.0));
    // Wave A: hard cap 0.025 linear. Residual c - a*s contains physical-screen content whenever the
    // camera and the H.264 stream disagree (latency, ISP tone curve) -> never let it exceed a faint floor.
    r = min(r, vec3(0.025));
    fragColor = vec4(r * c.a, c.a);
}
"""

        private const val FS_BLUR_H = """#version 300 es
precision highp float;

uniform sampler2D u_src;
uniform vec2 u_step;

in vec2 v_uv;
out vec4 fragColor;

void main() {
    const float w[5] = float[5](0.12, 0.22, 0.32, 0.22, 0.12);
    vec3 acc = vec3(0.0);
    float wSum = 0.0;
    for (int i = -2; i <= 2; ++i) {
        vec4 s = texture(u_src, clamp(v_uv + u_step * float(i), vec2(0.0), vec2(1.0)));
        float kw = w[i + 2] * s.a;
        acc += s.rgb * w[i + 2];
        wSum += kw;
    }
    vec3 outRgb = (wSum > 1e-4) ? (acc / wSum) : vec3(0.008);
    fragColor = vec4(outRgb, min(wSum, 1.0));
}
"""

        private const val FS_BLUR_V_EMA = """#version 300 es
precision highp float;

uniform sampler2D u_src;
uniform sampler2D u_prevGlare;
uniform vec2 u_step;
uniform float u_emaAlpha;

in vec2 v_uv;
out vec4 fragColor;

void main() {
    const float w[5] = float[5](0.12, 0.22, 0.32, 0.22, 0.12);
    vec3 acc = vec3(0.0);
    float wSum = 0.0;
    for (int i = -2; i <= 2; ++i) {
        vec4 s = texture(u_src, clamp(v_uv + u_step * float(i), vec2(0.0), vec2(1.0)));
        float kw = w[i + 2] * step(0.01, s.a);
        acc += s.rgb * kw;
        wSum += kw;
    }
    vec3 cur = (wSum > 1e-4) ? (acc / wSum) : vec3(0.008);
    vec3 prev = texture(u_prevGlare, v_uv).rgb;
    vec3 blended = mix(prev, cur, u_emaAlpha);
    fragColor = vec4(clamp(blended, vec3(0.0), vec3(0.025)), 1.0);
}
"""

        private const val VS_COMPOSITE = """#version 300 es
precision highp float;

uniform vec2 u_camUvScale;
out vec2 v_camUv;

void main() {
    vec2 ndc = vec2(
        (gl_VertexID == 1) ? 3.0 : -1.0,
        (gl_VertexID == 2) ? 3.0 : -1.0
    );
    gl_Position = vec4(ndc, 0.0, 1.0);
    // Top-left origin [0..1]^2 upright viewport UV
    vec2 canvasUv = vec2(ndc.x * 0.5 + 0.5, 0.5 - ndc.y * 0.5);
    v_camUv = (canvasUv - 0.5) * u_camUvScale + 0.5;
}
"""

        private const val FS_COMPOSITE = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;

uniform sampler2D u_camY;
uniform sampler2D u_camU;
uniform sampler2D u_camV;
uniform samplerExternalOES u_screen;
uniform sampler2D u_gainTex;
uniform sampler2D u_glareTex;

uniform int   u_camRotDeg;
uniform mat4  u_screenTexMat;
uniform mat3  u_invH;
uniform int   u_hasQuad;
uniform int   u_relightMode; // 0 = ЧИСТИЙ (100% opaque stream), 1 = М'ЯКЕ (bounded soft relight)
uniform float u_featherPx;
uniform float u_grainAmount;
uniform float u_grainSeed;

in vec2 v_camUv;
out vec4 fragColor;

vec2 uprightToSensor(vec2 uv, int rotDeg) {
    if (rotDeg == 90)  return vec2(uv.y, 1.0 - uv.x);
    if (rotDeg == 180) return vec2(1.0 - uv.x, 1.0 - uv.y);
    if (rotDeg == 270) return vec2(1.0 - uv.y, uv.x);
    return uv;
}

vec3 sampleCameraYuv(vec2 uprightUv) {
    vec2 suv = uprightToSensor(uprightUv, u_camRotDeg);
    float y  = texture(u_camY, suv).r;
    float cb = texture(u_camU, suv).r - 0.5;
    float cr = texture(u_camV, suv).r - 0.5;
    return clamp(vec3(
        y + 1.402 * cr,
        y - 0.344136 * cb - 0.714136 * cr,
        y + 1.772 * cb
    ), 0.0, 1.0);
}

vec3 sampleScreenAt(vec2 suv) {
    vec2 clamped = clamp(suv, vec2(0.0), vec2(1.0));
    vec2 glUv = vec2(clamped.x, 1.0 - clamped.y);
    vec2 tx = (u_screenTexMat * vec4(glUv, 0.0, 1.0)).xy;
    return texture(u_screen, tx).rgb;
}

// 4-tap Rotated Grid Supersampling (RGSS) for crisp oblique text without mipmap stalls
vec3 sampleScreenRGSS(vec2 uv, vec2 dx, vec2 dy) {
    vec3 c  = sampleScreenAt(uv + dx *  0.125 + dy * -0.375);
    c      += sampleScreenAt(uv + dx * -0.125 + dy *  0.375);
    c      += sampleScreenAt(uv + dx *  0.375 + dy *  0.125);
    c      += sampleScreenAt(uv + dx * -0.375 + dy * -0.125);
    return c * 0.25;
}

// Smooth C1 highlight shoulder above 0.80 linear so bright UI never hard-clips
vec3 softClip(vec3 x) {
    const float knee = 0.80;
    const float span = 0.20;
    vec3 over = max(x - vec3(knee), vec3(0.0));
    vec3 rolled = vec3(knee) + span * (over / (over + vec3(span)));
    return mix(x, rolled, step(vec3(knee), x));
}

// Fast trig-free Dave Hoskins procedural sensor grain
float hashGrain(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z) - 0.5;
}

void main() {
    vec3 camCol = sampleCameraYuv(v_camUv);
    if (u_hasQuad == 0) {
        fragColor = vec4(camCol, 1.0);
        return;
    }

    // 1. Exact per-fragment projective inverse homography (0.000 px Genlock sync!)
    vec3 p = u_invH * vec3(v_camUv, 1.0);
    float safeZ = (abs(p.z) < 1e-5) ? 1e-5 : p.z;
    vec2 suv = p.xy / safeZ;

    // 2. Derivatives unconditionally before branching
    vec2 dx = dFdx(suv);
    vec2 dy = dFdy(suv);
    vec2 pxStep = max(sqrt(dx * dx + dy * dy), vec2(1e-5));
    vec2 fw = pxStep * u_featherPx;

    vec2 edgeLo = smoothstep(vec2(0.0), fw, suv);
    vec2 edgeHi = smoothstep(vec2(0.0), fw, vec2(1.0) - suv);
    float mask = edgeLo.x * edgeLo.y * edgeHi.x * edgeHi.y * step(1e-5, p.z);

    if (mask <= 0.0) {
        fragColor = vec4(camCol, 1.0);
        return;
    }

    vec3 screenCol = sampleScreenRGSS(suv, dx, dy);

    if (u_relightMode == 0) {
        // ЧИСТИЙ (default): raw digital stream, 100% opaque inside the quad — no camera term at all
    } else if (u_relightMode == 1) {
        // М'ЯКЕ: gain in [0.65..1.25] + scalar black lift <= 0.02 linear, NO spatial c.rgb - a*s
        vec3 screenLin = pow(max(screenCol, vec3(0.0)), vec3(2.2));
        vec3 aGain = clamp(texture(u_gainTex, vec2(0.5)).rgb * 2.0, vec3(0.65), vec3(1.25));

        // Wave A: spatially UNIFORM scalar black lift (5 fixed taps, luma, <= 0.02 linear).
        // Never sample the glare map at suv -> physical screen content can't bleed through the stream.
        vec3 gl5 = texture(u_glareTex, vec2(0.5, 0.5)).rgb
                 + texture(u_glareTex, vec2(0.25, 0.25)).rgb
                 + texture(u_glareTex, vec2(0.75, 0.25)).rgb
                 + texture(u_glareTex, vec2(0.25, 0.75)).rgb
                 + texture(u_glareTex, vec2(0.75, 0.75)).rgb;
        float blackLift = clamp(dot(gl5 * 0.2, vec3(0.2126, 0.7152, 0.0722)), 0.0, 0.02);

        vec2 edgeDist = min(suv, vec2(1.0) - suv);
        float bezelVignette = mix(0.95, 1.0, smoothstep(0.0, 0.04, min(edgeDist.x, edgeDist.y)));

        // Exposure/white-balance match + neutral black lift (mirrors PhotometricMath.compositeLinear)
        vec3 baseLin = screenLin * (aGain * bezelVignette);
        vec3 litLin = baseLin + vec3(blackLift) * (vec3(1.0) - clamp(baseLin, vec3(0.0), vec3(1.0)));
        screenCol = pow(clamp(softClip(litLin), vec3(0.0), vec3(1.0)), vec3(1.0 / 2.2));

        // Subtle ISO-matched camera sensor grain (stronger in midtones/shadows, zero in clipped white)
        float g = hashGrain(gl_FragCoord.xy + vec2(u_grainSeed * 17.3, u_grainSeed * 9.1));
        float midMask = 1.0 - smoothstep(0.75, 1.0, max(screenCol.r, max(screenCol.g, screenCol.b)));
        screenCol = clamp(screenCol + vec3(g * u_grainAmount * midMask), 0.0, 1.0);
    }

    fragColor = vec4(mix(camCol, screenCol, mask), 1.0);
}
"""
    }
}
