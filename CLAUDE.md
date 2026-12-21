# screen-ar-swap — Claude Code Context

Local LAN zero-dependency AR screen replacement: Mac streams its clean display (`ScreenCaptureKit` + `VideoToolbox` H.264, markers excluded) while Android app tracks the physical screen and composites the clean digital stream in 60 FPS perspective-correct OpenGL ES 3.0.

## Commands
- Build & launch macOS server: `bash server/build.sh` → `./start.sh` (serves H.264 stream + Bonjour `_screenar._tcp` + `/ScreenAR.apk`)
- Build signed Android APK: `bash android/build_apk.sh` (outputs `dist/ScreenAR.apk`, uses local Gradle `.tools/gradle-8.10.2` + `openjdk@17`)
- Android JVM unit tests: `(cd android && ../.tools/gradle-8.10.2/bin/gradle --no-daemon testDebugUnitTest)`
- Native C tests (`tests/test_{apriltag_roundtrip,apriltag_bloom_regression,klt_tracker}.c`): compile & run with `clang`/`cc` against `third_party/apriltag` and `android/app/src/main/cpp/klt_tracker.cpp`.

## Current State & Next Step
- **Resume from `docs/HANDOFF.md`** — done / current state / exact next step / open risks live there.
- v2.0 baseline: commit `580ee29`.

## Key Docs (Read on Demand)
- `docs/BRAINSTORM_ARCHITECTURES.md` — forensic audit of v1.0.2 bugs (CameraX clock desync, `#B8B8B8` clipping) & why Variant B Genlock + KLT + GPU FBO was chosen.
- `docs/WAVE1_RESEARCH.md` & `PROJECT_PLAN.md` — original OSS research, `ScreenCaptureKit` caveats (`NSWindow.sharingType = .none` ignored on macOS 15+), shader math.

## Project Invariants
- Keep markers & `SCStream` in the same Swift process using `SCContentFilter(excludingApplications: [self])`.
- Always filter the **4 projected screen corners** (8 scalars), never the 9 homography matrix entries.
- Vendored C core lives in `third_party/apriltag/` — do not mix with app code or reformat.
- No new deps, `git commit`, or `git push` without explicit user approval.
