# HANDOFF — screen-ar-swap (2026-12-16)

## Done
- **Wave A — semi-transparent overlay fix** (`gl/ArRenderer.kt`, `tracking/PhotometricMath.kt`, `MainActivity.kt`)
  - Default lighting mode **ЧИСТИЙ**: `relightEnabled = false` → quad is 100% opaque digital stream (1.5 px AA edge only).
  - Shader `if (u_relightMode == 0) … else if (== 1)`; **М'ЯКЕ** (long-press «AR», persisted `relight_auto`): gain clamped `[0.65, 1.25]` (prior `[0.68, 1.15]`),
    residual capped 0.025, composite adds only a spatially uniform scalar black lift ≤ 0.02 linear
    (was a spatial camera residual up to 0.22 linear ≈ 50% sRGB → the "ghost").
  - EMA state re-seeds on every ЧИСТИЙ↔АВТО switch.
- **Wave B — 1-button АВТО-AR** (`com/screenar/app/auto/`)
  - `ScreenArPolicyRouter.kt` — pure `if / else if` router: Idle → IgnoreSelf → Root/VCAM → Meet/Zoom → Telegram/WhatsApp/Viber → Camera → unknown app → released (hide 5 s) → standby. Plus `resolveLaunchMode` and `CameraAvailabilityTracker`.
  - `ScreenArAutoService.kt` — foreground service (`connectedDevice`), `CameraManager.AvailabilityCallback`, `UsageStatsManager` foreground app, draggable overlay pill (`SYSTEM_ALERT_WINDOW`) or heads-up notification fallback, keeps Bonjour discovery warm (saves `last_ip`). **Never opens the camera.**
  - `ScreenArTileService.kt` — Quick Settings tile «АВТО-AR» (falls back to opening the app if FGS start is refused).
  - `VirtualCameraSink.kt` — `NoOpVirtualCameraSink` default; `ArRenderer.attachVirtualCamSurface()` renders the AR composite into a root/VCAM producer surface once a real sink is plugged into `VirtualCameraSinks.current`.
  - `MainActivity`: «АВТО» button, `singleTop`, launch extras (clean / record / photo), `ACTION_IMAGE_CAPTURE` (AR photo → `EXTRA_OUTPUT` or thumbnail), `ACTION_VIDEO_CAPTURE` (AR clip → `EXTRA_OUTPUT` or MediaStore URI), GPU snapshot `ArRenderer.requestSnapshot()`, `ownCameraActive` set in `onStart`/`onStop`.
- **Wave C:** 53/53 JVM tests (`ScreenArPolicyRouterTest` 19, `PhotometricRelightMathTest` 9, …), `bash android/build_apk.sh` clean, merged manifest verified with `aapt2`.

## Current State
- 2026-12-16 follow-up (made outside Claude Code, re-verified here): router `RETURN_COOLDOWN_MS = 8 s` after leaving ScreenAR (no pill reopen loop), `pickForegroundPackage` skips SystemUI/launchers/own package, UsageStats lookback 10 min.
- All changes are **uncommitted** (no commit/push without user approval). Native `cpp/` untouched → C tests not re-run.
- GLSL is not compiled on JVM; no phone was attached via adb, so nothing is device-verified yet.

## Exact Next Step — on-device checklist
1. `adb install -r dist/ScreenAR.apk`; `adb logcat -s ScreenAR-GL ScreenAR-Main ScreenAR-Auto` — no `GL program link failed`.
2. ЧИСТИЙ: dark-theme Mac window → overlay fully opaque, no physical-screen ghost. Long-press «AR» → М'ЯКЕ: still opaque, slightly matched brightness.
3. «АВТО: ВКЛ» → grant notifications / overlay / usage access → open Telegram video, Meet, system Camera: pill appears with the right buttons; closing camera hides it after 5 s; Telegram/Meet camera works normally.
4. Quick Settings: add tile «АВТО-AR», toggle on/off.
5. Telegram attach → camera chooser → ScreenAR → ● ФОТО returns AR photo; video variant returns clip.

## Open Risks
- If an app opens the camera during the 8 s cooldown and keeps it, no pill appears until it reopens the camera (tracker reports each open once).
- Android 14+ may refuse FGS start from the QS tile → handled by opening the app (2 taps instead of 1).
- `UsageStatsManager` event lag on some OEMs → falls back to the universal pill (still works).
- Tapping the pill while Telegram/Meet holds the camera moves the camera to ScreenAR (Android allows one camera owner); intended flow is screen share / record from ScreenAR.
- Root/VCAM: only the adapter + render sink exist; a concrete module-specific sink is still to be written once the user's root setup is known.
