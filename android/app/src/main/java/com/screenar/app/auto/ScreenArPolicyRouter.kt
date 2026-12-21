package com.screenar.app.auto

/**
 * Wave B: single deterministic `if / else if / else` policy router behind the 1-button «АВТО-AR».
 *
 * Pure Kotlin (no android.* imports) so every branch is covered by JVM unit tests. The Android glue
 * (`ScreenArAutoService`, `MainActivity`, `ScreenArTileService`) only gathers [AutoArInputState] and
 * executes the returned [RouterAction].
 */

enum class AppCategory { MEET_CALL, TELEGRAM, CAMERA, UNKNOWN }

enum class LaunchMode {
    STANDARD_PREVIEW,
    CLEAN_SHARE_SCREEN,
    INSTANT_RECORD,
    CAPTURE_PHOTO,
    CAPTURE_PHOTO_FOR_RESULT,
    CAPTURE_VIDEO_FOR_RESULT
}

data class AutoArInputState(
    val autoArArmed: Boolean,
    val ownCameraActive: Boolean,
    val externalCameraOpened: Boolean,
    val externalCameraJustReleased: Boolean,
    val virtualCamBridgeReady: Boolean,
    /** Foreground package from UsageStatsManager, or null when Usage Access is not granted. */
    val foregroundApp: String?,
    /** Current time (ms, same clock as [ownCameraReleasedAtMs]). Injected to keep the router pure. */
    val nowMs: Long = 0L,
    /** Time ScreenAR's own camera went active -> inactive, or -1 if never. */
    val ownCameraReleasedAtMs: Long = -1L
)

sealed class RouterAction {
    object Idle : RouterAction()
    object IgnoreSelf : RouterAction()
    data class StreamToVirtualCam(val foregroundApp: String?) : RouterAction()
    data class ShowFloatingPill(val primary: LaunchMode, val secondary: LaunchMode, val category: AppCategory) : RouterAction()
    data class HideFloatingPillDelayed(val delayMs: Long) : RouterAction()
    object StandbyKeepLanWarm : RouterAction()
}

object ScreenArPolicyRouter {

    const val HIDE_DELAY_MS = 5000L

    /** After returning from ScreenAR, ignore external camera opens for this long (prevents pill reopen loop). */
    const val RETURN_COOLDOWN_MS = 8_000L

    /** UsageStats lookback for the foreground-app query. */
    const val FOREGROUND_LOOKBACK_MS = 600_000L

    private val IGNORED_OVERLAY_SUBSTRINGS = listOf(
        "launcher", "trebuchet", "miui.home", "nexuslauncher", "sec.android.app.launcher"
    )

    fun isInReturnCooldown(nowMs: Long, ownCameraReleasedAtMs: Long): Boolean =
        ownCameraReleasedAtMs >= 0L && nowMs - ownCameraReleasedAtMs in 0L until RETURN_COOLDOWN_MS

    /** True for our own package, SystemUI and launchers: never a meaningful "camera app". */
    fun isIgnoredOverlayPackage(pkg: String?, ownPackage: String): Boolean {
        if (pkg.isNullOrBlank() || pkg == ownPackage || pkg == "com.android.systemui") return true
        val lower = pkg.lowercase()
        return IGNORED_OVERLAY_SUBSTRINGS.any { lower.contains(it) }
    }

    /** `foregroundPackages` = MOVE_TO_FOREGROUND package names, oldest first. Returns the latest meaningful one. */
    fun pickForegroundPackage(foregroundPackages: List<String?>, ownPackage: String): String? =
        foregroundPackages.lastOrNull { !isIgnoredOverlayPackage(it, ownPackage) }

    // Intent contract (string literals mirror MediaStore so this file stays Android-free)
    const val ACTION_IMAGE_CAPTURE = "android.media.action.IMAGE_CAPTURE"
    const val ACTION_VIDEO_CAPTURE = "android.media.action.VIDEO_CAPTURE"
    const val EXTRA_LAUNCH_MODE = "com.screenar.app.extra.LAUNCH_MODE"
    const val EXTRA_LAUNCH_CLEAN = "clean"
    const val EXTRA_LAUNCH_RECORD = "record"
    const val EXTRA_LAUNCH_PHOTO = "photo"

    val MEET_CALL_PACKAGES = setOf(
        "com.google.android.apps.tachyon",
        "com.google.android.apps.meetings",
        "us.zoom.videomeetings",
        "com.discord",
        "com.microsoft.teams"
    )

    val TELEGRAM_PACKAGES = setOf(
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "org.thunderdog.challegram",
        "com.whatsapp",
        "com.viber.voip"
    )

    val CAMERA_PACKAGES = setOf(
        "com.android.camera",
        "com.android.camera2",
        "com.google.android.GoogleCamera",
        "com.sec.android.app.camera",
        "com.oplus.camera"
    )

    fun classify(pkg: String?): AppCategory {
        if (pkg.isNullOrBlank()) {
            return AppCategory.UNKNOWN
        } else if (pkg in MEET_CALL_PACKAGES) {
            return AppCategory.MEET_CALL
        } else if (pkg in TELEGRAM_PACKAGES) {
            return AppCategory.TELEGRAM
        } else if (pkg in CAMERA_PACKAGES || pkg.contains(".camera", ignoreCase = true)) {
            return AppCategory.CAMERA
        } else {
            return AppCategory.UNKNOWN
        }
    }

    fun evaluate(state: AutoArInputState): RouterAction {
        val category = classify(state.foregroundApp)
        if (!state.autoArArmed) {
            return RouterAction.Idle
        } else if (state.ownCameraActive) {
            return RouterAction.IgnoreSelf
        } else if (state.externalCameraOpened && isInReturnCooldown(state.nowMs, state.ownCameraReleasedAtMs)) {
            return RouterAction.IgnoreSelf
        } else if (state.externalCameraOpened && state.virtualCamBridgeReady) {
            return RouterAction.StreamToVirtualCam(state.foregroundApp)
        } else if (state.externalCameraOpened && category == AppCategory.MEET_CALL) {
            return RouterAction.ShowFloatingPill(LaunchMode.CLEAN_SHARE_SCREEN, LaunchMode.INSTANT_RECORD, category)
        } else if (state.externalCameraOpened && category == AppCategory.TELEGRAM) {
            return RouterAction.ShowFloatingPill(LaunchMode.INSTANT_RECORD, LaunchMode.CLEAN_SHARE_SCREEN, category)
        } else if (state.externalCameraOpened && category == AppCategory.CAMERA) {
            return RouterAction.ShowFloatingPill(LaunchMode.INSTANT_RECORD, LaunchMode.CAPTURE_PHOTO, category)
        } else if (state.externalCameraOpened) {
            return RouterAction.ShowFloatingPill(LaunchMode.CLEAN_SHARE_SCREEN, LaunchMode.INSTANT_RECORD, AppCategory.UNKNOWN)
        } else if (state.externalCameraJustReleased) {
            return RouterAction.HideFloatingPillDelayed(HIDE_DELAY_MS)
        } else {
            return RouterAction.StandbyKeepLanWarm
        }
    }

    /** Incoming MainActivity intent -> launch mode. `launchExtra` is the value of [EXTRA_LAUNCH_MODE]. */
    fun resolveLaunchMode(action: String?, launchExtra: String?): LaunchMode {
        if (action == ACTION_IMAGE_CAPTURE) {
            return LaunchMode.CAPTURE_PHOTO_FOR_RESULT
        } else if (action == ACTION_VIDEO_CAPTURE) {
            return LaunchMode.CAPTURE_VIDEO_FOR_RESULT
        } else if (launchExtra == EXTRA_LAUNCH_CLEAN) {
            return LaunchMode.CLEAN_SHARE_SCREEN
        } else if (launchExtra == EXTRA_LAUNCH_RECORD) {
            return LaunchMode.INSTANT_RECORD
        } else if (launchExtra == EXTRA_LAUNCH_PHOTO) {
            return LaunchMode.CAPTURE_PHOTO
        } else {
            return LaunchMode.STANDARD_PREVIEW
        }
    }

    /** LaunchMode -> extra value to put into a PendingIntent for MainActivity. */
    fun extraFor(mode: LaunchMode): String? = when (mode) {
        LaunchMode.CLEAN_SHARE_SCREEN -> EXTRA_LAUNCH_CLEAN
        LaunchMode.INSTANT_RECORD -> EXTRA_LAUNCH_RECORD
        LaunchMode.CAPTURE_PHOTO -> EXTRA_LAUNCH_PHOTO
        else -> null
    }

    fun labelFor(mode: LaunchMode): String = when (mode) {
        LaunchMode.CLEAN_SHARE_SCREEN -> "MEET / SHARE"
        LaunchMode.INSTANT_RECORD -> "● ВІДЕО"
        LaunchMode.CAPTURE_PHOTO -> "ФОТО"
        else -> "ScreenAR"
    }
}

/**
 * Pure camera-availability tracker: folds `onCameraUnavailable/onCameraAvailable(id)` events into the
 * booleans the router needs. Keeps the set of camera ids held by *other* apps.
 */
class CameraAvailabilityTracker {
    private val busyIds = linkedSetOf<String>()
    private var releasedPending = false

    /** @return true if this is a genuinely new external open (not caused by ScreenAR itself). */
    fun onUnavailable(cameraId: String, ownCameraActive: Boolean): Boolean {
        if (ownCameraActive) return false
        releasedPending = false
        return busyIds.add(cameraId)
    }

    fun onAvailable(cameraId: String) {
        if (busyIds.remove(cameraId) && busyIds.isEmpty()) releasedPending = true
    }

    fun reset() {
        busyIds.clear()
        releasedPending = false
    }

    val externalCameraOpened: Boolean get() = busyIds.isNotEmpty()

    /** One-shot: true exactly once after the last external camera was released. */
    fun consumeJustReleased(): Boolean {
        val r = releasedPending
        releasedPending = false
        return r
    }
}
