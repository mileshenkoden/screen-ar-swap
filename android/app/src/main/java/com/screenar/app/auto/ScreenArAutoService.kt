package com.screenar.app.auto

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.service.quicksettings.TileService
import android.content.ComponentName
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.screenar.app.MainActivity
import com.screenar.app.R
import com.screenar.app.net.ServerDiscovery

/**
 * Wave B3: 1-button «АВТО-AR» foreground service.
 *
 * - NEVER opens the camera itself (Telegram / Meet / Camera keep full access).
 * - Listens to `CameraManager.AvailabilityCallback`; on every event builds [AutoArInputState] and
 *   executes [ScreenArPolicyRouter.evaluate].
 * - Keeps Bonjour discovery of the Mac warm and remembers its IP for an instant connect.
 */
class ScreenArAutoService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var cameraManager: CameraManager
    private val tracker = CameraAvailabilityTracker()
    private var discovery: ServerDiscovery? = null

    private var pillView: View? = null
    private var pillShowingNotification = false
    private val hideRunnable = Runnable { hidePillNow() }

    private val availabilityCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraUnavailable(cameraId: String) {
            if (tracker.onUnavailable(cameraId, AutoArRuntime.ownCameraActive)) route()
        }

        override fun onCameraAvailable(cameraId: String) {
            tracker.onAvailable(cameraId)
            route()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            AutoArRuntime.setArmed(this, false)
            requestTileRefresh(this)
            stopSelf()
            return START_NOT_STICKY
        }
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        try {
            ServiceCompat.startForeground(this, NOTIF_ID_SERVICE, buildServiceNotification(), type)
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException / SecurityException (e.g. START_STICKY restart from background)
            Log.w(TAG, "startForeground refused, disarming", e)
            AutoArRuntime.setArmed(this, false)
            requestTileRefresh(this)
            stopSelf()
            return START_NOT_STICKY
        }
        AutoArRuntime.setArmed(this, true)

        if (!started) {
            started = true
            cameraManager.registerAvailabilityCallback(availabilityCallback, handler)
            AutoArRuntime.listener = { own -> handler.post { if (own) { tracker.reset(); hidePillNow() } } }
            startLanWarm()
        }
        requestTileRefresh(this)
        return START_STICKY
    }

    private var started = false

    override fun onDestroy() {
        if (started) {
            try { cameraManager.unregisterAvailabilityCallback(availabilityCallback) } catch (_: Exception) {}
        }
        AutoArRuntime.listener = null
        handler.removeCallbacksAndMessages(null)
        hidePillNow()
        discovery?.stop()
        discovery = null
        super.onDestroy()
    }

    // MARK: - Router dispatch

    private fun route() {
        val state = AutoArInputState(
            autoArArmed = AutoArRuntime.isArmed(this),
            ownCameraActive = AutoArRuntime.ownCameraActive,
            externalCameraOpened = tracker.externalCameraOpened,
            externalCameraJustReleased = tracker.consumeJustReleased(),
            virtualCamBridgeReady = VirtualCameraSinks.current.isAvailable(),
            foregroundApp = if (tracker.externalCameraOpened) foregroundPackage() else null,
            nowMs = System.currentTimeMillis(),
            ownCameraReleasedAtMs = AutoArRuntime.ownCameraReleasedAtMs
        )
        val action = ScreenArPolicyRouter.evaluate(state)
        Log.i(TAG, "route $state -> $action")
        when (action) {
            is RouterAction.Idle -> stopSelf()
            is RouterAction.IgnoreSelf -> hidePillNow()
            is RouterAction.StreamToVirtualCam -> {
                // Root/VCAM bridge: open ScreenAR in clean mode; MainActivity attaches the sink surface.
                hidePillNow()
                launchMain(LaunchMode.CLEAN_SHARE_SCREEN)
            }
            is RouterAction.ShowFloatingPill -> showPill(action)
            is RouterAction.HideFloatingPillDelayed -> {
                handler.removeCallbacks(hideRunnable)
                handler.postDelayed(hideRunnable, action.delayMs)
            }
            is RouterAction.StandbyKeepLanWarm -> Unit
        }
    }

    /** Latest resumed package via UsageStatsManager, or null when Usage Access is not granted. */
    private fun foregroundPackage(): String? {
        if (!hasUsageAccess(this)) return null
        return try {
            val usm = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val now = System.currentTimeMillis()
            val events = usm.queryEvents(now - ScreenArPolicyRouter.FOREGROUND_LOOKBACK_MS, now)
            val ev = UsageEvents.Event()
            val pkgs = ArrayList<String?>()
            while (events.hasNextEvent()) {
                events.getNextEvent(ev)
                @Suppress("DEPRECATION")
                if (ev.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) pkgs.add(ev.packageName)
            }
            ScreenArPolicyRouter.pickForegroundPackage(pkgs, packageName)
        } catch (e: Exception) {
            Log.w(TAG, "UsageStats query failed", e)
            null
        }
    }

    // MARK: - Floating 1-tap pill (overlay) or heads-up notification fallback

    private fun showPill(action: RouterAction.ShowFloatingPill) {
        handler.removeCallbacks(hideRunnable)
        if (Settings.canDrawOverlays(this)) {
            showOverlayPill(action)
        } else {
            showPillNotification(action)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showOverlayPill(action: RouterAction.ShowFloatingPill) {
        hidePillNow()
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dp = resources.displayMetrics.density

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xE60D1117.toInt())
            setPadding((6 * dp).toInt(), (4 * dp).toInt(), (6 * dp).toInt(), (4 * dp).toInt())
        }
        val handle = TextView(this).apply {
            text = "AR ⠿"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 13f
            setPadding((6 * dp).toInt(), 0, (8 * dp).toInt(), 0)
            gravity = Gravity.CENTER_VERTICAL
        }
        root.addView(handle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT))
        root.addView(pillButton(action.primary, 0xFF1F6FEB.toInt()))
        root.addView(pillButton(action.secondary, 0xFF238636.toInt()))
        root.addView(Button(this).apply {
            text = "✕"
            setTextColor(0xFFFFFFFF.toInt())
            backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF30363D.toInt())
            minWidth = 0; minimumWidth = 0
            setOnClickListener { hidePillNow() }
        })

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (12 * dp).toInt()
            y = (120 * dp).toInt()
        }

        // Drag by the "AR ⠿" handle
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        handle.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = ev.rawX; downY = ev.rawY; startX = lp.x; startY = lp.y; true }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = startX + (ev.rawX - downX).toInt()
                    lp.y = startY + (ev.rawY - downY).toInt()
                    try { wm.updateViewLayout(root, lp) } catch (_: Exception) {}
                    true
                }
                else -> false
            }
        }

        try {
            wm.addView(root, lp)
            pillView = root
        } catch (e: Exception) {
            Log.w(TAG, "Overlay add failed, falling back to notification", e)
            showPillNotification(action)
        }
    }

    private fun pillButton(mode: LaunchMode, color: Int): Button = Button(this).apply {
        text = ScreenArPolicyRouter.labelFor(mode)
        setTextColor(0xFFFFFFFF.toInt())
        textSize = 12f
        isAllCaps = false
        backgroundTintList = android.content.res.ColorStateList.valueOf(color)
        setOnClickListener {
            hidePillNow()
            launchMain(mode)
        }
    }

    private fun showPillNotification(action: RouterAction.ShowFloatingPill) {
        val n = NotificationCompat.Builder(this, CHANNEL_PILL)
            .setSmallIcon(R.drawable.ic_tile_ar)
            .setContentTitle("Камера відкрита — запустити AR?")
            .setContentText("1 тап: ${ScreenArPolicyRouter.labelFor(action.primary)} або ${ScreenArPolicyRouter.labelFor(action.secondary)}")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setAutoCancel(true)
            .setContentIntent(mainPendingIntent(action.primary, 11))
            .addAction(0, ScreenArPolicyRouter.labelFor(action.primary), mainPendingIntent(action.primary, 12))
            .addAction(0, ScreenArPolicyRouter.labelFor(action.secondary), mainPendingIntent(action.secondary, 13))
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try {
            nm.notify(NOTIF_ID_PILL, n)
            pillShowingNotification = true
        } catch (e: SecurityException) {
            Log.w(TAG, "POST_NOTIFICATIONS not granted", e)
        }
    }

    private fun hidePillNow() {
        handler.removeCallbacks(hideRunnable)
        pillView?.let { v ->
            try { (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v) } catch (_: Exception) {}
        }
        pillView = null
        if (pillShowingNotification) {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIF_ID_PILL)
            pillShowingNotification = false
        }
    }

    private fun launchMain(mode: LaunchMode) {
        startActivity(mainIntent(this, mode).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun mainPendingIntent(mode: LaunchMode, requestCode: Int): PendingIntent =
        PendingIntent.getActivity(
            this, requestCode,
            mainIntent(this, mode).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    // MARK: - LAN warm standby (no camera)

    private fun startLanWarm() {
        if (discovery != null) return
        try {
            discovery = ServerDiscovery(this) { found ->
                getSharedPreferences(AutoArRuntime.PREFS, Context.MODE_PRIVATE)
                    .edit().putString("last_ip", found.host).apply()
            }.also { it.start() }
        } catch (e: Exception) {
            Log.w(TAG, "LAN discovery start failed", e)
        }
    }

    // MARK: - Notifications

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL_SERVICE, "АВТО-AR (фон)", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_PILL, "АВТО-AR: камера відкрита", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun buildServiceNotification(): Notification {
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ScreenArAutoService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_tile_ar)
            .setContentTitle("АВТО-AR увімкнено")
            .setContentText("Чекаю, поки Telegram / Meet / Камера відкриє камеру. Камеру не тримаю.")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(mainPendingIntent(LaunchMode.STANDARD_PREVIEW, 10))
            .addAction(0, "Вимкнути", stop)
            .build()
    }

    companion object {
        private const val TAG = "ScreenAR-Auto"
        const val ACTION_STOP = "com.screenar.app.auto.STOP"
        private const val CHANNEL_SERVICE = "screenar_auto"
        private const val CHANNEL_PILL = "screenar_pill"
        private const val NOTIF_ID_SERVICE = 4201
        private const val NOTIF_ID_PILL = 4202

        fun mainIntent(ctx: Context, mode: LaunchMode): Intent =
            Intent(ctx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                ScreenArPolicyRouter.extraFor(mode)?.let { putExtra(ScreenArPolicyRouter.EXTRA_LAUNCH_MODE, it) }
            }

        /** Arms АВТО-AR. Throws if Android forbids a background FGS start (caller falls back to UI). */
        fun start(ctx: Context) {
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, ScreenArAutoService::class.java))
            } catch (e: Exception) {
                AutoArRuntime.setArmed(ctx, false)
                requestTileRefresh(ctx)
                throw e
            }
            AutoArRuntime.setArmed(ctx, true)
        }

        fun stop(ctx: Context) {
            AutoArRuntime.setArmed(ctx, false)
            ctx.stopService(Intent(ctx, ScreenArAutoService::class.java))
            requestTileRefresh(ctx)
        }

        fun requestTileRefresh(ctx: Context) {
            try {
                TileService.requestListeningState(ctx, ComponentName(ctx, ScreenArTileService::class.java))
            } catch (_: Exception) {
            }
        }

        fun hasUsageAccess(ctx: Context): Boolean {
            val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
            } else {
                @Suppress("DEPRECATION")
                ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
            }
            return mode == AppOpsManager.MODE_ALLOWED
        }
    }
}
