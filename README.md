# screen-ar-swap

🇺🇦 *Локальна LAN-система доповненої реальності: телефон бачить фізичний екран Mac і в реальному часі підміняє його чистим цифровим потоком у перспективно-коректному OpenGL ES 3.0 (60 FPS).*

**Point your phone at a laptop and see its *clean* screen composited over the physical one — perspective-correct, 60 FPS, zero cloud, zero third-party AR SDKs.**

The Mac streams its own display (with the tracking markers excluded) over the LAN. The Android app locates the physical screen with AprilTags, tracks it with KLT optical flow and the gyroscope, and replaces it with the streamed frames using an OpenGL ES 3.0 homography warp.

## How it works

```mermaid
flowchart LR
  subgraph Mac["macOS server (Swift)"]
    SC[ScreenCaptureKit<br/>markers excluded] --> VT[VideoToolbox<br/>H.264]
    VT --> NET[Network.framework<br/>TCP + Bonjour _screenar._tcp]
    MK[AprilTag 25h9<br/>corner overlay] -.visible on the real screen.-> PHY((Physical screen))
  end
  NET -- LAN / hotspot --> DEC
  subgraph Phone["Android app (Kotlin + NDK C++17)"]
    CAM[Camera frame] --> DET[AprilTag detect<br/>4 ROIs]
    CAM --> KLT[KLT optical flow]
    GYR[Gyroscope] --> FUSE
    DET --> FUSE[Corner filter<br/>anti-jump gating]
    KLT --> FUSE
    DEC[MediaCodec<br/>H.264 decode] --> GL
    FUSE --> GL[OpenGL ES 3.0<br/>homography composite<br/>+ FBO photometric relighting]
  end
  PHY -.seen by.-> CAM
```

**Single-Frame Genlock** — the camera background and the homography used for the composite are taken from the *same* camera frame `T` (`AImageReader` → `AHardwareBuffer` → `EGLImage`), so there is no clock desync between background and overlay (the 3.16× / "swimming" bugs of v1.0.x). See `docs/BRAINSTORM_ARCHITECTURES.md`.

## Features

- Mac: `ScreenCaptureKit` capture that excludes its own marker overlay (`SCContentFilter(excludingApplications: [self])`), hardware H.264 via `VideoToolbox`, Bonjour discovery, built-in HTTP endpoint serving the APK.
- Android: 4-ROI AprilTag (tag25h9) detection in C, C++17 pyramidal KLT tracker, 60 FPS gyro-assisted tracking, anti-jump gating on the 4 projected screen corners.
- GPU composite in OpenGL ES 3.0 with antialiased edges; lighting modes: *clean* (fully opaque), *soft* (gain-matched photometric relighting via FBO).
- Auto-AR mode: foreground service, Quick Settings tile, overlay pill that appears when an app opens the camera (Meet/Zoom/Telegram/…), AR photo/video capture intents.

## Requirements

- macOS 13+ (Screen Recording permission), Xcode command-line tools (`swiftc`).
- Android 8.0+ (API 26), arm64-v8a / armeabi-v7a device.
- Build: JDK 17, Android SDK (API 35) + NDK 27.2.12479018, `curl`/`unzip` (Gradle 8.10.2 is downloaded locally to `.tools/`).
- Both devices on the same LAN / hotspot.

## Build

```bash
# 1. Vendored AprilTag C core (not committed; BSD-2-Clause)
bash scripts/fetch_apriltag.sh          # pinned to v3.4.5, no-op if already present

# 2. macOS server
bash server/build.sh                    # -> bin/screenar-server

# 3. Android APK
cp android/keystore.properties.example android/keystore.properties   # optional, see below
bash android/build_apk.sh               # -> dist/ScreenAR.apk
```

**Signing.** Release signing is read from `android/keystore.properties` (gitignored) or the `SCREENAR_KEYSTORE_FILE`, `SCREENAR_KEYSTORE_PASSWORD`, `SCREENAR_KEY_ALIAS`, `SCREENAR_KEY_PASSWORD` environment variables. Without them Gradle falls back to the debug key. If `keystore.properties` is missing, `build_apk.sh` generates a fresh local keystore with a random password. Keys are never committed.

**SDK path.** `ANDROID_HOME` defaults to `~/Library/Android/sdk`; override it in your environment if needed.

No prebuilt APK is published — build it yourself.

## Usage

```bash
./start.sh            # builds the server if needed, starts streaming + serves /ScreenAR.apk
./bin/screenar-server --fps 60 --bitrate <bps> --max-width <px> --marker-size <px> --no-overlay
```

1. Grant Screen Recording permission to the terminal on first run.
2. Install the APK on the phone (`adb install -r dist/ScreenAR.apk`, or open `http://<mac-ip>:<http-port>/ScreenAR.apk`).
3. Open ScreenAR; it discovers the Mac via Bonjour. Point the camera at the Mac screen.

## Tuning notes

- Lighting mode: default is **clean** (opaque). Long-press the «AR» button to switch to **soft** relighting (gain clamped to [0.65, 1.25], uniform black lift ≤ 0.02 linear).
- Filter the 4 projected corners (8 scalars), never the 9 homography entries — it keeps the quad rigid under noise.
- On macOS 15+ `NSWindow.sharingType = .none` is ignored by ScreenCaptureKit, so markers and capture live in one process and use app-level exclusion.
- Bigger markers (`--marker-size`) improve detection at oblique angles at the cost of screen area.

## Limitations

- Not yet device-verified for the Auto-AR service on all OEMs (UsageStats lag, FGS restrictions from the QS tile on Android 14+).
- Only one app can own the camera at a time on Android.
- Virtual-camera (root/VCAM) output exists as an adapter only; no concrete sink is shipped.
- macOS only on the server side; same-LAN only.

## Project structure

```
android/          Kotlin app (gl/, tracking/, net/, auto/) + NDK C/C++ (AprilTag JNI, KLT)
server/           Swift macOS server (capture, encode, markers, network)
tests/            Native C tests (AprilTag round-trip, bloom regression, KLT)
scripts/          fetch_apriltag.sh
docs/             Research, architecture audit, handoff notes
third_party/      apriltag/ (fetched, gitignored)
start.sh          Launch helper
```

Android JVM tests: `cd android && ../.tools/gradle-8.10.2/bin/gradle --no-daemon testDebugUnitTest`.

## License

MIT — see [LICENSE](LICENSE).

Third-party: [AprilTag](https://github.com/AprilRobotics/apriltag) (BSD-2-Clause, © AprilRobotics / Regents of the University of Michigan) is fetched at build time and is not part of this repository's license.
