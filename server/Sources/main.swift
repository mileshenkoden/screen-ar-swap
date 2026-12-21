import Foundation
import AppKit

struct CLIOptions {
    var streamPort: UInt16 = 8765
    var httpPort: UInt16 = 8766
    var fps: Int = 60
    var bitrate: Int = 6_000_000
    var maxWidth: Int = 1920
    var maxHeight: Int = 1080
    var markerSizePt: CGFloat = 108.0
    var insetPt: CGFloat = 12.0
    var showOverlay: Bool = true
    var apkPath: String? = nil

    static func parse() -> CLIOptions {
        var opts = CLIOptions()
        let args = CommandLine.arguments
        var i = 1
        while i < args.count {
            let arg = args[i]
            switch arg {
            case "--port":
                if i + 1 < args.count, let p = UInt16(args[i + 1]) {
                    opts.streamPort = p
                    opts.httpPort = p &+ 1
                    i += 1
                }
            case "--http-port":
                if i + 1 < args.count, let p = UInt16(args[i + 1]) {
                    opts.httpPort = p
                    i += 1
                }
            case "--fps":
                if i + 1 < args.count, let v = Int(args[i + 1]) { opts.fps = max(15, min(60, v)); i += 1 }
            case "--bitrate":
                if i + 1 < args.count, let v = Int(args[i + 1]) { opts.bitrate = max(1_000_000, v); i += 1 }
            case "--max-width":
                if i + 1 < args.count, let v = Int(args[i + 1]) { opts.maxWidth = max(640, v); i += 1 }
            case "--marker-size":
                if i + 1 < args.count, let v = Double(args[i + 1]) { opts.markerSizePt = CGFloat(max(36, v)); i += 1 }
            case "--inset":
                if i + 1 < args.count, let v = Double(args[i + 1]) { opts.insetPt = CGFloat(max(0, v)); i += 1 }
            case "--no-overlay":
                opts.showOverlay = false
            case "--apk":
                if i + 1 < args.count { opts.apkPath = args[i + 1]; i += 1 }
            default:
                break
            }
            i += 1
        }
        if opts.apkPath == nil {
            let defaultApk = FileManager.default.currentDirectoryPath + "/dist/ScreenAR.apk"
            if FileManager.default.fileExists(atPath: defaultApk) {
                opts.apkPath = defaultApk
            }
        }
        return opts
    }
}

final class AppDelegate: NSObject, NSApplicationDelegate {
    let options: CLIOptions
    let overlay = MarkerOverlayController()
    var streamer: ScreenStreamer?
    var netServer: ScreenARNetworkServer?
    private var sigIntSource: DispatchSourceSignal?

    init(options: CLIOptions) {
        self.options = options
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        guard let mainScreen = NSScreen.main else {
            fputs("[ScreenAR] ERROR: No main screen available.\n", stderr)
            NSApp.terminate(nil)
            return
        }

        // 1. Show 4-corner AprilTag `tag25h9` overlay (click-through, excluded from ScreenCaptureKit)
        overlay.show(
            on: mainScreen,
            markerSizePt: options.markerSizePt,
            insetPt: options.insetPt,
            visible: options.showOverlay
        )

        // Compute capture resolution capped at 1920x1080 (H.264 Level <= 4.2) and 16-aligned
        // so every Android hardware MediaCodec accepts it cleanly (e.g. MBA 2560x1664 -> 1648x1072).
        let scale = mainScreen.backingScaleFactor
        let nativeW = Int(mainScreen.frame.width * scale)
        let nativeH = Int(mainScreen.frame.height * scale)
        let ratio = min(
            1.0,
            Double(options.maxWidth) / Double(max(1, nativeW)),
            Double(options.maxHeight) / Double(max(1, nativeH))
        )
        let capW = max(16, (Int((Double(nativeW) * ratio).rounded()) / 16) * 16)
        let capH = max(16, (Int((Double(nativeH) * ratio).rounded()) / 16) * 16)

        let hostName = Host.current().localizedName ?? ProcessInfo.processInfo.hostName
        let hello = HelloPayload(
            version: 1,
            name: hostName,
            streamPort: options.streamPort,
            width: capW,
            height: capH,
            fps: options.fps,
            markerFamily: "tag25h9",
            markers: overlay.markerSpecs
        )

        // 2. Start TCP H.264 stream server + Bonjour `_screenar._tcp` + HTTP APK download server
        let server = ScreenARNetworkServer(
            streamPort: options.streamPort,
            httpPort: options.httpPort,
            hello: hello,
            apkPath: options.apkPath
        )
        let cap = ScreenStreamer(width: capW, height: capH, fps: options.fps, bitrate: options.bitrate)

        cap.onCodecConfig = { csd in
            server.updateCodecConfig(csd)
        }
        cap.onEncodedFrame = { data, isKey, tsMs in
            server.broadcastFrame(data, isKeyframe: isKey, tsMs: tsMs)
        }
        server.onClientConnected = { [weak cap] in
            cap?.requestKeyframe()
        }

        self.netServer = server
        self.streamer = cap

        do {
            try server.start()
        } catch {
            fputs("[ScreenAR] Network server error: \(error)\n", stderr)
            NSApp.terminate(nil)
            return
        }

        // Print LAN banner + QR code
        let lanIP = LanUtils.preferredIPv4()
        let downloadUrl = "http://\(lanIP):\(options.httpPort)/"
        print("\n============================================================")
        print("  ScreenAR Server запущено!")
        print("  Ноутбук:   \(hostName) (\(capW)x\(capH) @ \(options.fps) fps)")
        print("  Стрім:     tcp://\(lanIP):\(options.streamPort)  (Bonjour: _screenar._tcp)")
        print("  APK / Web: \(downloadUrl)")
        print("  Маркери:   \(options.showOverlay ? "4 кути AprilTag tag25h9 (виключені зі стріму)" : "ВИМКНЕНО")")
        print("============================================================\n")
        print("  Скануй QR камерою телефону для завантаження ScreenAR.apk:")
        print(LanUtils.renderTerminalQR(downloadUrl))
        print("\n  Натисни Ctrl+C щоб зупинити.\n")
        fflush(stdout)

        // 3. Start ScreenCaptureKit capture
        Task {
            do {
                try await cap.start()
            } catch {
                fputs("[ScreenAR] ScreenCaptureKit error: \(error.localizedDescription)\n", stderr)
                fputs("[ScreenAR] Перевір дозвіл: Системні параметри -> Приватність і безпека -> Запис екрана.\n", stderr)
                await MainActor.run { NSApp.terminate(nil) }
            }
        }

        // Graceful Ctrl+C shutdown
        signal(SIGINT, SIG_IGN)
        let sigSrc = DispatchSource.makeSignalSource(signal: SIGINT, queue: .main)
        sigSrc.setEventHandler { [weak self] in
            fputs("\n[ScreenAR] Зупинка сервера...\n", stderr)
            self?.streamer?.stop()
            self?.netServer?.stop()
            self?.overlay.hide()
            NSApp.terminate(nil)
        }
        sigSrc.resume()
        self.sigIntSource = sigSrc
    }
}

let app = NSApplication.shared
app.setActivationPolicy(.accessory) // No Dock icon, keeps overlay above full-screen apps
let delegate = AppDelegate(options: CLIOptions.parse())
app.delegate = delegate
app.run()
