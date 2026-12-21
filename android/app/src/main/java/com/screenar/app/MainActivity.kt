package com.screenar.app

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.display.DisplayManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.screenar.app.auto.AutoArRuntime
import com.screenar.app.auto.LaunchMode
import com.screenar.app.auto.ScreenArAutoService
import com.screenar.app.auto.ScreenArPolicyRouter
import com.screenar.app.auto.ScreenArTileService
import com.screenar.app.auto.VirtualCameraSinks
import com.screenar.app.gl.ArRenderer
import com.screenar.app.net.H264StreamClient
import com.screenar.app.net.ServerDiscovery
import com.screenar.app.tracking.AprilTagDetector
import com.screenar.app.tracking.HomographyTracker
import com.screenar.app.tracking.PhotometricMath
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var surfaceView: SurfaceView
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var btnRecord: Button
    private lateinit var btnCleanMode: Button
    private lateinit var btnToggleAr: Button
    private lateinit var btnAutoAr: Button
    private lateinit var cleanHint: TextView

    private lateinit var renderer: ArRenderer
    private lateinit var detector: AprilTagDetector
    private val tracker = HomographyTracker()
    private var discovery: ServerDiscovery? = null
    private var streamClient: H264StreamClient? = null

    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var analysisUseCase: ImageAnalysis? = null
    private var displayManager: DisplayManager? = null
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            syncCameraTargetRotation()
        }
    }

    private var cameraStarted = false
    private var surfaceReady = false
    private var isConnected = false
    private var connectedName = ""
    private var activeHost: String? = null
    private var currentTags = 0
    private var currentFps = 0
    private var cleanMode = false
    private var kltTrackedCount = 0

    // Wave B: launch mode from АВТО-AR pill / notification / system camera intent
    private var launchMode = LaunchMode.STANDARD_PREVIEW
    private var captureOutputUri: Uri? = null
    private var pendingAutoRecord = false
    private var virtualCamAttached = false

    // Live Camera2 hardware exposure metadata (updated at 30-60 Hz in CaptureCallback)
    @Volatile
    private var livePriorGain = 0.85f
    @Volatile
    private var liveGrainAmount = 0.01f

    // Video Recording state
    private var mediaRecorder: MediaRecorder? = null
    private var recordingUri: Uri? = null
    private var isRecording = false
    private var recStartMs = 0L
    private val recTimerRunnable = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val sec = ((System.currentTimeMillis() - recStartMs) / 1000L).toInt()
            btnRecord.text = String.format(Locale.US, "СТОП %02d:%02d", sec / 60, sec % 60)
            mainHandler.postDelayed(this, 500)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val camOk = grants[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (camOk) {
            maybeStartCamera()
        } else {
            Toast.makeText(this, "Потрібен дозвіл на камеру для роботи ScreenAR", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        surfaceView = findViewById(R.id.surfaceView)
        topBar = findViewById(R.id.topBar)
        bottomBar = findViewById(R.id.bottomBar)
        statusDot = findViewById(R.id.statusDot)
        statusText = findViewById(R.id.statusText)
        btnRecord = findViewById(R.id.btnRecord)
        btnCleanMode = findViewById(R.id.btnCleanMode)
        btnToggleAr = findViewById(R.id.btnToggleAr)
        btnAutoAr = findViewById(R.id.btnAutoAr)
        cleanHint = findViewById(R.id.cleanHint)

        detector = AprilTagDetector()

        renderer = ArRenderer(
            onScreenSurfaceReady = { _ ->
                surfaceReady = true
                mainHandler.post {
                    maybeStartCamera()
                    startNetworking()
                    maybeStartPendingRecord()
                    maybeAttachVirtualCam()
                }
            },
            onFpsUpdate = { fps ->
                currentFps = fps
                mainHandler.post { updateStatusLabel() }
            }
        )

        surfaceView.holder.addCallback(this)

        surfaceView.setOnClickListener {
            if (cleanMode) setCleanMode(false)
        }
        topBar.setOnClickListener { showManualConnectDialog() }

        btnRecord.setOnClickListener { onShutterPressed() }
        btnCleanMode.setOnClickListener {
            setCleanMode(!cleanMode)
        }
        btnToggleAr.setOnClickListener {
            renderer.arEnabled = !renderer.arEnabled
            btnToggleAr.text = if (renderer.arEnabled) "AR: ВКЛ" else "AR: ВИМК"
        }
        // Wave A: long-press toggles lighting mode. Default ЧИСТИЙ = 100% opaque digital screen.
        renderer.relightEnabled = getSharedPreferences("screenar", MODE_PRIVATE)
            .getBoolean(PREF_RELIGHT_AUTO, false)
        btnToggleAr.setOnLongClickListener {
            val auto = !renderer.relightEnabled
            renderer.relightEnabled = auto
            getSharedPreferences("screenar", MODE_PRIVATE).edit().putBoolean(PREF_RELIGHT_AUTO, auto).apply()
            Toast.makeText(
                this,
                if (auto) "СВІТЛО: М'ЯКЕ (обмежене підлаштування)" else "СВІТЛО: ЧИСТИЙ (100% непрозорий)",
                Toast.LENGTH_SHORT
            ).show()
            true
        }

        btnAutoAr.setOnClickListener { toggleAutoAr() }
        updateAutoArButton()

        displayManager = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        displayManager?.registerDisplayListener(displayListener, mainHandler)

        requestRequiredPermissions()
        applyLaunchIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyLaunchIntent(intent)
    }

    override fun onStart() {
        // Before CameraX reopens the camera: the АВТО-AR service must ignore our own camera events
        AutoArRuntime.setOwnCameraActive(true)
        super.onStart()
        updateAutoArButton()
    }

    override fun onStop() {
        super.onStop()
        AutoArRuntime.setOwnCameraActive(false)
    }

    // MARK: - Wave B: launch modes (if / elif router) + 1-button АВТО-AR

    private fun applyLaunchIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(ScreenArTileService.EXTRA_ARM_FROM_TILE, false) && !AutoArRuntime.isArmed(this)) {
            toggleAutoAr()
        }
        val mode = ScreenArPolicyRouter.resolveLaunchMode(
            intent.action,
            intent.getStringExtra(ScreenArPolicyRouter.EXTRA_LAUNCH_MODE)
        )
        launchMode = mode
        captureOutputUri = null
        if (mode == LaunchMode.CAPTURE_PHOTO_FOR_RESULT || mode == LaunchMode.CAPTURE_VIDEO_FOR_RESULT) {
            @Suppress("DEPRECATION")
            captureOutputUri = intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT) as? Uri
        }

        if (mode == LaunchMode.CLEAN_SHARE_SCREEN) {
            setCleanMode(true)
            maybeAttachVirtualCam()
        } else if (mode == LaunchMode.INSTANT_RECORD) {
            setCleanMode(false)
            pendingAutoRecord = true
            maybeStartPendingRecord()
        } else if (mode == LaunchMode.CAPTURE_PHOTO || mode == LaunchMode.CAPTURE_PHOTO_FOR_RESULT) {
            setCleanMode(false)
            Toast.makeText(this, "Наведи на екран і натисни ● ФОТО", Toast.LENGTH_SHORT).show()
        } else if (mode == LaunchMode.CAPTURE_VIDEO_FOR_RESULT) {
            setCleanMode(false)
            Toast.makeText(this, "Натисни ● ЗАПИС, потім СТОП — відео повернеться в додаток", Toast.LENGTH_SHORT).show()
        }
        updateShutterLabel()
    }

    private fun updateShutterLabel() {
        if (isRecording) return
        btnRecord.text = if (launchMode == LaunchMode.CAPTURE_PHOTO || launchMode == LaunchMode.CAPTURE_PHOTO_FOR_RESULT) "● ФОТО" else "● ЗАПИС"
    }

    private fun onShutterPressed() {
        if (launchMode == LaunchMode.CAPTURE_PHOTO || launchMode == LaunchMode.CAPTURE_PHOTO_FOR_RESULT) {
            takeArPhoto(forResult = launchMode == LaunchMode.CAPTURE_PHOTO_FOR_RESULT)
        } else if (isRecording) {
            stopRecording()
        } else if (launchMode == LaunchMode.CAPTURE_VIDEO_FOR_RESULT) {
            startRecording(captureOutputUri)
        } else {
            startRecording()
        }
    }

    private fun maybeStartPendingRecord() {
        if (!pendingAutoRecord || !surfaceReady || !cameraStarted) return
        // Give the GL surface + first camera/stream frames a moment before the encoder starts
        mainHandler.postDelayed({
            if (pendingAutoRecord && !isRecording && !isFinishing) {
                pendingAutoRecord = false
                startRecording()
            }
        }, 900)
    }

    private fun maybeAttachVirtualCam() {
        val sink = VirtualCameraSinks.current
        if (virtualCamAttached || !surfaceReady || !sink.isAvailable()) return
        val surface = sink.acquireSurface(1280, 720) ?: return
        renderer.attachVirtualCamSurface(surface, 1280, 720)
        virtualCamAttached = true
    }

    private fun toggleAutoAr() {
        if (AutoArRuntime.isArmed(this)) {
            ScreenArAutoService.stop(this)
        } else {
            try {
                ScreenArAutoService.start(this)
            } catch (e: Exception) {
                Log.e(TAG, "Cannot start АВТО-AR service", e)
                AutoArRuntime.setArmed(this, false)
                Toast.makeText(this, "Не вдалося увімкнути АВТО-AR: ${e.message}", Toast.LENGTH_LONG).show()
            }
            promptAutoArPermissions()
        }
        updateAutoArButton()
    }

    private fun updateAutoArButton() {
        if (!::btnAutoAr.isInitialized) return
        val armed = AutoArRuntime.isArmed(this)
        btnAutoAr.text = if (armed) "АВТО: ВКЛ" else "АВТО: ВИМК"
        btnAutoAr.backgroundTintList = android.content.res.ColorStateList.valueOf(
            if (armed) 0xFF8957E5.toInt() else 0xFF30363D.toInt()
        )
    }

    private fun promptAutoArPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
        val needOverlay = !Settings.canDrawOverlays(this)
        val needUsage = !ScreenArAutoService.hasUsageAccess(this)
        if (!needOverlay && !needUsage) return
        val msg = buildString {
            append("АВТО-AR працює й так (через сповіщення). Для найкращого 1-тап досвіду:\n")
            if (needOverlay) append("\n• «Поверх інших вікон» — плаваюча кнопка AR над Telegram / Meet / Камерою")
            if (needUsage) append("\n• «Доступ до використання» — щоб знати, який додаток відкрив камеру")
        }
        val b = AlertDialog.Builder(this)
            .setTitle("АВТО-AR: дозволи")
            .setMessage(msg)
            .setNegativeButton("Пізніше", null)
        if (needOverlay) {
            b.setPositiveButton("Поверх вікон") { _, _ ->
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        }
        if (needUsage) {
            b.setNeutralButton("Доступ до використання") { _, _ ->
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            }
        }
        b.show()
    }

    // MARK: - AR photo (GPU snapshot of the exact preview composite)

    private fun takeArPhoto(forResult: Boolean) {
        renderer.requestSnapshot { bmp ->
            mainHandler.post { onArPhoto(bmp, forResult) }
        }
    }

    private fun onArPhoto(bmp: Bitmap?, forResult: Boolean) {
        if (bmp == null) {
            Toast.makeText(this, "Не вдалося зробити фото", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            if (forResult) {
                val out = captureOutputUri
                if (out != null) {
                    contentResolver.openOutputStream(out)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                        ?: throw IllegalStateException("Cannot open EXTRA_OUTPUT")
                    setResult(RESULT_OK, Intent().setData(out))
                } else {
                    // No EXTRA_OUTPUT: contract says return a small thumbnail in "data"
                    val scale = 320f / maxOf(bmp.width, bmp.height)
                    val thumb = Bitmap.createScaledBitmap(bmp, maxOf(1, (bmp.width * scale).toInt()), maxOf(1, (bmp.height * scale).toInt()), true)
                    setResult(RESULT_OK, Intent().putExtra("data", thumb))
                }
                finish()
            } else {
                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "ScreenAR_$timestamp.jpg")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ScreenAR")
                    }
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("Cannot create MediaStore image entry")
                contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                Toast.makeText(this, "Фото збережено в Галерею (Pictures/ScreenAR)", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Log.e(TAG, "AR photo save failed", e)
            Toast.makeText(this, "Помилка збереження фото: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        syncCameraTargetRotation()
    }

    private fun currentDisplayRotation(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay?.rotation ?: Surface.ROTATION_0
        }
    }

    private fun syncCameraTargetRotation() {
        analysisUseCase?.targetRotation = currentDisplayRotation()
    }

    private fun requestRequiredPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    // MARK: - SurfaceHolder.Callback
    override fun surfaceCreated(holder: SurfaceHolder) {
        renderer.attachPreviewSurface(holder.surface, surfaceView.width, surfaceView.height)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        renderer.resizePreview(width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (isRecording) stopRecording()
        renderer.detachPreviewSurface()
    }

    // MARK: - Single-Stream Genlock CameraX (ImageAnalysis ONLY -> 0.000 px desync!)
    @OptIn(ExperimentalCamera2Interop::class)
    private fun maybeStartCamera() {
        if (cameraStarted || !surfaceReady) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        cameraStarted = true

        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()

            val analysisRes = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(
                    ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                )
                .build()

            val analysisBuilder = ImageAnalysis.Builder()
                .setResolutionSelector(analysisRes)
                .setTargetRotation(currentDisplayRotation())
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)

            // Attach Camera2 hardware metadata listener (ISO + Exposure Time -> EV100 prior & grain)
            // and request continuous video autofocus + smooth 30-60 fps range.
            val ext = Camera2Interop.Extender(analysisBuilder)
            ext.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            ext.setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    val expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
                    val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
                    val aperture = result.get(CaptureResult.LENS_APERTURE) ?: 1.8f
                    val ev100 = PhotometricMath.computeEv100(expNs, iso, aperture)
                    livePriorGain = PhotometricMath.priorGainFromEv100(ev100)
                    liveGrainAmount = PhotometricMath.grainAmountFromIso(iso)
                }
            })

            val analysis = analysisBuilder.build()
            analysisUseCase = analysis

            analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                try {
                    val w = imageProxy.width
                    val h = imageProxy.height
                    val rot = imageProxy.imageInfo.rotationDegrees
                    val tsNs = imageProxy.imageInfo.timestamp
                    val tsSec = tsNs / 1_000_000_000.0

                    val yPlane = imageProxy.planes[0]
                    val uPlane = imageProxy.planes[1]
                    val vPlane = imageProxy.planes[2]

                    // 1. Pack tight Y/U/V into inactive Genlock slot + build half-res Y for KLT (~0.5 ms)
                    val slot = renderer.acquireWriteSlot(w, h)
                    val packed = detector.packYuvForGenlock(
                        yPlane.buffer, yPlane.buffer.position(), yPlane.rowStride, yPlane.pixelStride,
                        uPlane.buffer, uPlane.buffer.position(), uPlane.rowStride, uPlane.pixelStride,
                        vPlane.buffer, vPlane.buffer.position(), vPlane.rowStride, vPlane.pixelStride,
                        w, h,
                        slot.yBuf, slot.uBuf, slot.vBuf
                    )
                    if (!packed) return@setAnalyzer

                    // 2. Run 4-level pyramidal KLT optical flow (~2-3 ms) -> 8-DoF delta homography H_klt
                    val kltPairs = detector.trackKlt(rot)
                    kltTrackedCount = kltPairs.size / 4
                    val hKltDelta = HomographyTracker.solveRansacDeltaHomography(kltPairs)

                    // 3. Predict 4 marker ROIs using exact KLT motion (handles lateral hand shift & OIS!)
                    val rois = tracker.predictMarkerRois(w, h, rot, hKltDelta)
                    slot.yBuf.position(0)
                    val detections = detector.detect(
                        yBuffer = slot.yBuf,
                        width = w,
                        height = h,
                        rowStride = w,
                        pixelStride = 1,
                        rotationDeg = rot,
                        roiRects = rois
                    )

                    // 4. Fuse AprilTag absolute corners + KLT 8-DoF motion
                    val track = tracker.update(detections, tsSec, tsNs, rot, hKltDelta)

                    // Refresh KLT bezel/screen corners whenever >= 2 tags lock cleanly or KLT points thin out
                    if (track.hasQuad && (track.visibleTags >= 2 || kltTrackedCount < 20)) {
                        val bounds = tracker.expandedSensorBounds(w, h, rot)
                        if (bounds != null) {
                            detector.seedKlt(bounds[0], bounds[1], bounds[2], bounds[3])
                        }
                    } else if (!track.hasQuad) {
                        detector.resetKlt()
                    }

                    // 5. Commit atomic Genlock frame (exact camera YUV + exact homography for THIS frame!)
                    slot.rotationDeg = rot
                    slot.hasQuad = track.hasQuad
                    System.arraycopy(track.invHColMajor, 0, slot.invHColMajor, 0, 9)
                    System.arraycopy(track.fwdHColMajor, 0, slot.fwdHColMajor, 0, 9)
                    System.arraycopy(tracker.markerMaskBoxes(), 0, slot.markerBoxes, 0, 16)
                    slot.priorGain = livePriorGain
                    slot.grainAmount = liveGrainAmount
                    renderer.commitGenlockFrame()

                    if (currentTags != track.visibleTags) {
                        currentTags = track.visibleTags
                        mainHandler.post { updateStatusLabel() }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Genlock analysis frame error", e)
                } finally {
                    imageProxy.close()
                }
            }

            try {
                provider.unbindAll()
                // Single-stream bind: ImageAnalysis ONLY -> zero Preview-vs-Analysis desync!
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
                maybeStartPendingRecord()
                maybeAttachVirtualCam()
            } catch (e: Exception) {
                Log.e(TAG, "CameraX bind failed", e)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    // MARK: - Auto-discovery (Bonjour `_screenar._tcp`) + H.264 Stream
    private fun startNetworking() {
        if (streamClient != null) return

        val client = H264StreamClient(
            outputSurfaceProvider = { renderer.getScreenSurface() },
            onHello = { hello ->
                tracker.updateMarkerSpecs(hello.markers)
                mainHandler.post {
                    connectedName = hello.name
                    activeHost?.let { host ->
                        getSharedPreferences("screenar", MODE_PRIVATE).edit().putString("last_ip", host).apply()
                    }
                    updateStatusLabel()
                }
            },
            onStatus = { connected, msg ->
                mainHandler.post {
                    isConnected = connected
                    if (!connected) connectedName = msg
                    updateStatusLabel()
                }
            }
        )
        streamClient = client

        val disc = ServerDiscovery(this) { found ->
            mainHandler.post {
                val target = found.host to found.port
                if (!isConnected && streamClient?.currentTarget != target) {
                    connectToHost(found.host, found.port)
                }
            }
        }
        discovery = disc
        disc.start()

        val prefs = getSharedPreferences("screenar", MODE_PRIVATE)
        val savedIp = prefs.getString("last_ip", null)
        if (!savedIp.isNullOrBlank()) {
            connectToHost(savedIp, 8765)
        }
    }

    private fun connectToHost(host: String, port: Int) {
        activeHost = host
        streamClient?.connect(host, port)
    }

    private fun showManualConnectDialog() {
        val prefs = getSharedPreferences("screenar", MODE_PRIVATE)
        val input = EditText(this).apply {
            hint = "Наприклад: 192.168.1.42"
            setText(prefs.getString("last_ip", ""))
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle("IP ноутбука (порт 8765)")
            .setMessage("Зазвичай ноутбук знаходиться автоматично по Wi-Fi. Якщо Wi-Fi блокує автопошук, введи IP із консолі Mac:")
            .setView(input)
            .setPositiveButton("Підключити") { _, _ ->
                val ip = input.text.toString().trim()
                if (ip.isNotEmpty()) {
                    connectToHost(ip, 8765)
                }
            }
            .setNegativeButton("Скасувати", null)
            .show()
    }

    // MARK: - Clean Fullscreen Mode (for Google Meet / Zoom / Telegram Share Screen)
    private fun setCleanMode(enabled: Boolean) {
        cleanMode = enabled
        val vis = if (enabled) View.GONE else View.VISIBLE
        topBar.visibility = vis
        bottomBar.visibility = vis

        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (enabled) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            cleanHint.visibility = View.VISIBLE
            mainHandler.postDelayed({ cleanHint.visibility = View.GONE }, 2200)
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            cleanHint.visibility = View.GONE
        }
    }

    // MARK: - Hardware Video Recording straight to Android Gallery
    private fun startRecording(targetUri: Uri? = null) {
        try {
            val uri = targetUri ?: run {
                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, "ScreenAR_$timestamp.mp4")
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/ScreenAR")
                    }
                }
                contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("Cannot create MediaStore video entry")
            }
            recordingUri = uri
            val pfd = contentResolver.openFileDescriptor(uri, "w")
                ?: throw IllegalStateException("Cannot open video file descriptor")

            val isPortrait = surfaceView.height >= surfaceView.width
            val recW = if (isPortrait) 720 else 1280
            val recH = if (isPortrait) 1280 else 720
            val hasAudio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

            val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
            if (hasAudio) {
                mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            }
            mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setOutputFile(pfd.fileDescriptor)
            mr.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            mr.setVideoSize(recW, recH)
            mr.setVideoFrameRate(30)
            mr.setVideoEncodingBitRate(8_000_000)
            if (hasAudio) {
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                mr.setAudioEncodingBitRate(128_000)
                mr.setAudioSamplingRate(44_100)
            }
            mr.prepare()
            val recSurface = mr.surface
            mr.start()
            pfd.close()

            mediaRecorder = mr
            renderer.startRecordingSurface(recSurface, recW, recH)
            isRecording = true
            recStartMs = System.currentTimeMillis()
            btnRecord.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFFDA3633.toInt())
            mainHandler.post(recTimerRunnable)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start recording", e)
            Toast.makeText(this, "Помилка запису: ${e.message}", Toast.LENGTH_SHORT).show()
            stopRecording()
        }
    }

    private fun stopRecording() {
        if (!isRecording && mediaRecorder == null) return
        isRecording = false
        mainHandler.removeCallbacks(recTimerRunnable)
        renderer.stopRecordingSurface()
        try {
            mediaRecorder?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaRecorder?.release()
        } catch (_: Exception) {
        }
        mediaRecorder = null
        btnRecord.text = "● ЗАПИС"
        btnRecord.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF238636.toInt())
        val savedUri = recordingUri
        recordingUri = null
        if (savedUri != null && launchMode == LaunchMode.CAPTURE_VIDEO_FOR_RESULT) {
            // System VIDEO_CAPTURE contract: hand the AR clip back to the calling app
            setResult(RESULT_OK, Intent().setData(savedUri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            finish()
        } else if (savedUri != null) {
            Toast.makeText(this, "Відео збережено в Галерею (Movies/ScreenAR)", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateStatusLabel() {
        statusDot.setBackgroundColor(if (isConnected) 0xFF3FB950.toInt() else 0xFFD29922.toInt())
        val hostPart = if (isConnected) connectedName else (connectedName.ifBlank { "Пошук ноутбука..." })
        statusText.text = "$hostPart  ·  $currentTags/4 + KLT  ·  $currentFps FPS"
    }

    override fun onDestroy() {
        super.onDestroy()
        displayManager?.unregisterDisplayListener(displayListener)
        if (isRecording) stopRecording()
        discovery?.stop()
        streamClient?.disconnect()
        if (virtualCamAttached) {
            renderer.detachVirtualCamSurface()
            VirtualCameraSinks.current.release()
            virtualCamAttached = false
        }
        renderer.release()
        detector.close()
        analysisExecutor.shutdown()
    }

    companion object {
        private const val TAG = "ScreenAR-Main"
        private const val PREF_RELIGHT_AUTO = "relight_auto"
    }
}
