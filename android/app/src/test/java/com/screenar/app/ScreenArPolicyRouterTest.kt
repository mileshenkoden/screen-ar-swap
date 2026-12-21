package com.screenar.app

import com.screenar.app.auto.AppCategory
import com.screenar.app.auto.AutoArInputState
import com.screenar.app.auto.CameraAvailabilityTracker
import com.screenar.app.auto.LaunchMode
import com.screenar.app.auto.RouterAction
import com.screenar.app.auto.ScreenArPolicyRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wave B5: every `if / else if / else` branch of the 1-button АВТО-AR router + launch-mode router. */
class ScreenArPolicyRouterTest {

    private fun state(
        armed: Boolean = true,
        own: Boolean = false,
        opened: Boolean = false,
        released: Boolean = false,
        vcam: Boolean = false,
        app: String? = null,
        now: Long = 0L,
        releasedAt: Long = -1L
    ) = AutoArInputState(armed, own, opened, released, vcam, app, now, releasedAt)

    // ---------- evaluate(): 9 branches ----------

    @Test
    fun disarmedIsIdleEvenIfCameraOpened() {
        assertEquals(RouterAction.Idle, ScreenArPolicyRouter.evaluate(state(armed = false, opened = true, app = "org.telegram.messenger", vcam = true)))
    }

    @Test
    fun ownCameraIsIgnored() {
        assertEquals(RouterAction.IgnoreSelf, ScreenArPolicyRouter.evaluate(state(own = true, opened = true, vcam = true)))
    }

    @Test
    fun rootVcamBridgeWinsOverAppCategories() {
        val a = ScreenArPolicyRouter.evaluate(state(opened = true, vcam = true, app = "us.zoom.videomeetings"))
        assertEquals(RouterAction.StreamToVirtualCam("us.zoom.videomeetings"), a)
    }

    @Test
    fun meetCallShowsCleanShareFirst() {
        for (pkg in ScreenArPolicyRouter.MEET_CALL_PACKAGES) {
            val a = ScreenArPolicyRouter.evaluate(state(opened = true, app = pkg)) as RouterAction.ShowFloatingPill
            assertEquals(LaunchMode.CLEAN_SHARE_SCREEN, a.primary)
            assertEquals(LaunchMode.INSTANT_RECORD, a.secondary)
            assertEquals(AppCategory.MEET_CALL, a.category)
        }
    }

    @Test
    fun telegramShowsInstantRecordFirst() {
        for (pkg in ScreenArPolicyRouter.TELEGRAM_PACKAGES) {
            val a = ScreenArPolicyRouter.evaluate(state(opened = true, app = pkg)) as RouterAction.ShowFloatingPill
            assertEquals(LaunchMode.INSTANT_RECORD, a.primary)
            assertEquals(LaunchMode.CLEAN_SHARE_SCREEN, a.secondary)
            assertEquals(AppCategory.TELEGRAM, a.category)
        }
    }

    @Test
    fun systemCameraShowsRecordAndPhoto() {
        for (pkg in ScreenArPolicyRouter.CAMERA_PACKAGES + "com.xiaomi.camera.app" + "com.huawei.camera") {
            val a = ScreenArPolicyRouter.evaluate(state(opened = true, app = pkg)) as RouterAction.ShowFloatingPill
            assertEquals(pkg, LaunchMode.INSTANT_RECORD, a.primary)
            assertEquals(LaunchMode.CAPTURE_PHOTO, a.secondary)
            assertEquals(AppCategory.CAMERA, a.category)
        }
    }

    @Test
    fun unknownAppOrNoUsageAccessFallsBackToUniversalPill() {
        for (pkg in listOf(null, "", "com.instagram.android")) {
            val a = ScreenArPolicyRouter.evaluate(state(opened = true, app = pkg)) as RouterAction.ShowFloatingPill
            assertEquals(LaunchMode.CLEAN_SHARE_SCREEN, a.primary)
            assertEquals(LaunchMode.INSTANT_RECORD, a.secondary)
            assertEquals(AppCategory.UNKNOWN, a.category)
        }
    }

    @Test
    fun releasedCameraHidesPillAfter5s() {
        assertEquals(RouterAction.HideFloatingPillDelayed(5000L), ScreenArPolicyRouter.evaluate(state(released = true)))
    }

    @Test
    fun idleCameraIsStandbyKeepLanWarm() {
        assertEquals(RouterAction.StandbyKeepLanWarm, ScreenArPolicyRouter.evaluate(state()))
        // vcam ready but nothing opened -> still standby (never streams on its own)
        assertEquals(RouterAction.StandbyKeepLanWarm, ScreenArPolicyRouter.evaluate(state(vcam = true)))
    }

    // ---------- resolveLaunchMode(): 6 branches ----------

    @Test
    fun launchModeRouterCoversEveryBranch() {
        val r = ScreenArPolicyRouter
        assertEquals(LaunchMode.CAPTURE_PHOTO_FOR_RESULT, r.resolveLaunchMode("android.media.action.IMAGE_CAPTURE", r.EXTRA_LAUNCH_RECORD))
        assertEquals(LaunchMode.CAPTURE_VIDEO_FOR_RESULT, r.resolveLaunchMode("android.media.action.VIDEO_CAPTURE", null))
        assertEquals(LaunchMode.CLEAN_SHARE_SCREEN, r.resolveLaunchMode("android.intent.action.MAIN", r.EXTRA_LAUNCH_CLEAN))
        assertEquals(LaunchMode.INSTANT_RECORD, r.resolveLaunchMode(null, r.EXTRA_LAUNCH_RECORD))
        assertEquals(LaunchMode.CAPTURE_PHOTO, r.resolveLaunchMode(null, r.EXTRA_LAUNCH_PHOTO))
        assertEquals(LaunchMode.STANDARD_PREVIEW, r.resolveLaunchMode("android.intent.action.MAIN", null))
        assertEquals(LaunchMode.STANDARD_PREVIEW, r.resolveLaunchMode(null, "garbage"))
    }

    @Test
    fun pillExtrasRoundTripThroughLaunchRouter() {
        for (mode in listOf(LaunchMode.CLEAN_SHARE_SCREEN, LaunchMode.INSTANT_RECORD, LaunchMode.CAPTURE_PHOTO)) {
            assertEquals(mode, ScreenArPolicyRouter.resolveLaunchMode(null, ScreenArPolicyRouter.extraFor(mode)))
        }
        assertNull(ScreenArPolicyRouter.extraFor(LaunchMode.STANDARD_PREVIEW))
    }

    // ---------- CameraAvailabilityTracker ----------

    @Test
    fun trackerIgnoresOwnCameraAndDetectsExternalOpen() {
        val t = CameraAvailabilityTracker()
        assertFalse(t.onUnavailable("0", ownCameraActive = true))
        assertFalse(t.externalCameraOpened)
        assertTrue(t.onUnavailable("1", ownCameraActive = false))
        assertTrue(t.externalCameraOpened)
        // Duplicate event for same id is not a new open (debounce)
        assertFalse(t.onUnavailable("1", ownCameraActive = false))
    }

    @Test
    fun trackerReleaseIsOneShotAndOnlyAfterLastCamera() {
        val t = CameraAvailabilityTracker()
        t.onUnavailable("0", false)
        t.onUnavailable("1", false)
        t.onAvailable("0")
        assertTrue(t.externalCameraOpened)
        assertFalse(t.consumeJustReleased())
        t.onAvailable("1")
        assertFalse(t.externalCameraOpened)
        assertTrue(t.consumeJustReleased())
        assertFalse("one-shot", t.consumeJustReleased())
        // Our own camera closing (never tracked) must not trigger a release
        t.onAvailable("0")
        assertFalse(t.consumeJustReleased())
    }

    // ---------- Bug #2: return cooldown ----------

    @Test
    fun returnCooldownSuppressesPill() {
        val a = ScreenArPolicyRouter.evaluate(state(opened = true, app = "org.telegram.messenger", now = 13_000L, releasedAt = 10_000L))
        assertEquals(RouterAction.IgnoreSelf, a)
        assertEquals(RouterAction.IgnoreSelf, ScreenArPolicyRouter.evaluate(state(opened = true, vcam = true, now = 10_000L, releasedAt = 10_000L)))
        assertEquals(RouterAction.IgnoreSelf, ScreenArPolicyRouter.evaluate(state(opened = true, now = 17_999L, releasedAt = 10_000L)))
    }

    @Test
    fun returnCooldownExpiredShowsPill() {
        val a = ScreenArPolicyRouter.evaluate(state(opened = true, app = "org.telegram.messenger", now = 18_000L, releasedAt = 10_000L))
        assertTrue(a is RouterAction.ShowFloatingPill)
    }

    @Test
    fun neverReleasedMeansNoCooldown() {
        assertFalse(ScreenArPolicyRouter.isInReturnCooldown(1_000L, -1L))
        assertTrue(ScreenArPolicyRouter.evaluate(state(opened = true)) is RouterAction.ShowFloatingPill)
    }

    // ---------- Bug #3: foreground package selection ----------

    @Test
    fun foregroundPickSkipsSystemUiLaunchersAndOwnPackage() {
        val own = "com.screenar.app"
        val list = listOf(
            "org.telegram.messenger",
            "com.android.systemui",
            "com.google.android.apps.nexuslauncher",
            "com.miui.home",
            "com.sec.android.app.launcher",
            "com.android.launcher3",
            "com.teslacoilsw.trebuchet",
            own
        )
        assertEquals("org.telegram.messenger", ScreenArPolicyRouter.pickForegroundPackage(list, own))
    }

    @Test
    fun foregroundPickPicksLatestMeaningfulAndHandlesEmpty() {
        val own = "com.screenar.app"
        assertEquals("us.zoom.videomeetings", ScreenArPolicyRouter.pickForegroundPackage(listOf("org.telegram.messenger", "us.zoom.videomeetings", "com.android.systemui"), own))
        assertNull(ScreenArPolicyRouter.pickForegroundPackage(emptyList(), own))
        assertNull(ScreenArPolicyRouter.pickForegroundPackage(listOf("com.android.systemui", null, own), own))
        assertEquals(600_000L, ScreenArPolicyRouter.FOREGROUND_LOOKBACK_MS)
    }

    @Test
    fun reopenCancelsPendingRelease() {
        val t = CameraAvailabilityTracker()
        t.onUnavailable("0", false)
        t.onAvailable("0")
        t.onUnavailable("0", false)
        assertFalse(t.consumeJustReleased())
        assertTrue(t.externalCameraOpened)
    }
}
