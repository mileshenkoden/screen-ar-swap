import Foundation
import Network
import CoreImage

struct HelloPayload: Codable {
    let version: Int
    let name: String
    let streamPort: UInt16
    let width: Int
    let height: Int
    let fps: Int
    let markerFamily: String
    let markers: [MarkerSpec]
}

enum PacketType: UInt8 {
    case hello = 0x01
    case codecConfig = 0x02
    case keyframe = 0x03
    case deltaFrame = 0x04
}

/// Manages:
/// 1. TCP low-latency H.264 stream server (`TCP_NODELAY`) + Bonjour `_screenar._tcp`
/// 2. Tiny built-in HTTP server serving `/`, `/info`, and `/ScreenAR.apk` for zero-friction install
final class ScreenARNetworkServer {
    let streamPort: UInt16
    let httpPort: UInt16
    let helloPayload: HelloPayload
    let apkPath: String?

    var onClientConnected: (() -> Void)?

    private var streamListener: NWListener?
    private var httpListener: NWListener?
    private let netQueue = DispatchQueue(label: "screenar.net", qos: .userInitiated)

    private final class Client {
        let id = UUID()
        let conn: NWConnection
        var inFlightWrites = 0
        var waitingForKeyframe = true
        init(conn: NWConnection) { self.conn = conn }
    }

    private var clients: [UUID: Client] = [:]
    private var helloData: Data
    private var latestCodecConfig: Data?

    init(streamPort: UInt16, httpPort: UInt16, hello: HelloPayload, apkPath: String?) {
        self.streamPort = streamPort
        self.httpPort = httpPort
        self.helloPayload = hello
        self.apkPath = apkPath
        self.helloData = (try? JSONEncoder().encode(hello)) ?? Data()
    }

    func start() throws {
        // 1. TCP Stream Listener with TCP_NODELAY + Bonjour `_screenar._tcp`
        let tcpOpts = NWProtocolTCP.Options()
        tcpOpts.noDelay = true
        tcpOpts.enableKeepalive = true
        let streamParams = NWParameters(tls: nil, tcp: tcpOpts)
        streamParams.allowLocalEndpointReuse = true

        guard let nwStreamPort = NWEndpoint.Port(rawValue: streamPort) else {
            throw NSError(domain: "ScreenAR", code: 2, userInfo: [NSLocalizedDescriptionKey: "Invalid stream port"])
        }
        let sListener = try NWListener(using: streamParams, on: nwStreamPort)
        let txt = NWTXTRecord(["ip": LanUtils.preferredIPv4()])
        sListener.service = NWListener.Service(name: helloPayload.name, type: "_screenar._tcp", txtRecord: txt)
        sListener.newConnectionHandler = { [weak self] conn in
            self?.acceptStreamClient(conn)
        }
        sListener.stateUpdateHandler = { state in
            if case .failed(let err) = state {
                fputs("[ScreenAR] Stream listener failed: \(err)\n", stderr)
            }
        }
        sListener.start(queue: netQueue)
        self.streamListener = sListener

        // 2. Tiny HTTP Listener for `/`, `/info`, and `/ScreenAR.apk`
        let httpParams = NWParameters.tcp
        httpParams.allowLocalEndpointReuse = true
        if let nwHttpPort = NWEndpoint.Port(rawValue: httpPort) {
            let hListener = try NWListener(using: httpParams, on: nwHttpPort)
            hListener.newConnectionHandler = { [weak self] conn in
                self?.handleHttpConnection(conn)
            }
            hListener.start(queue: netQueue)
            self.httpListener = hListener
        }
    }

    func stop() {
        streamListener?.cancel()
        httpListener?.cancel()
        netQueue.sync {
            for client in clients.values {
                client.conn.cancel()
            }
            clients.removeAll()
        }
    }

    func updateCodecConfig(_ csd: Data) {
        netQueue.async { [weak self] in
            guard let self = self else { return }
            self.latestCodecConfig = csd
            let packet = Self.framePacket(type: .codecConfig, tsMs: 0, payload: csd)
            for client in self.clients.values {
                self.sendPacket(packet, to: client, isEssential: true)
            }
        }
    }

    func broadcastFrame(_ annexB: Data, isKeyframe: Bool, tsMs: UInt32) {
        netQueue.async { [weak self] in
            guard let self = self, !self.clients.isEmpty else { return }
            let type: PacketType = isKeyframe ? .keyframe : .deltaFrame
            let packet = Self.framePacket(type: type, tsMs: tsMs, payload: annexB)
            for client in self.clients.values {
                if client.waitingForKeyframe {
                    guard isKeyframe else { continue }
                    client.waitingForKeyframe = false
                }
                // Drop delta frames if socket queue backs up (>3 frames in flight) and resync on next IDR
                if !isKeyframe && client.inFlightWrites >= 3 {
                    client.waitingForKeyframe = true
                    self.onClientConnected?()
                    continue
                }
                self.sendPacket(packet, to: client, isEssential: isKeyframe)
            }
        }
    }

    private func acceptStreamClient(_ conn: NWConnection) {
        let client = Client(conn: conn)
        conn.stateUpdateHandler = { [weak self] state in
            guard let self = self else { return }
            switch state {
            case .ready:
                self.clients[client.id] = client
                fputs("[ScreenAR] Phone connected (\(conn.endpoint)) — active clients: \(self.clients.count)\n", stderr)
                let helloPkt = Self.framePacket(type: .hello, tsMs: 0, payload: self.helloData)
                self.sendPacket(helloPkt, to: client, isEssential: true)
                if let csd = self.latestCodecConfig {
                    let csdPkt = Self.framePacket(type: .codecConfig, tsMs: 0, payload: csd)
                    self.sendPacket(csdPkt, to: client, isEssential: true)
                }
                self.onClientConnected?()
                self.watchForDisconnect(client)
            case .failed(let err):
                if self.clients.removeValue(forKey: client.id) != nil {
                    fputs("[ScreenAR] Phone failed (\(err)) — active clients: \(self.clients.count)\n", stderr)
                }
            case .cancelled:
                if self.clients.removeValue(forKey: client.id) != nil {
                    fputs("[ScreenAR] Phone disconnected — active clients: \(self.clients.count)\n", stderr)
                }
            default:
                break
            }
        }
        conn.start(queue: netQueue)
    }

    private func watchForDisconnect(_ client: Client) {
        client.conn.receive(minimumIncompleteLength: 1, maximumLength: 256) { [weak self] _, _, isComplete, err in
            if isComplete || err != nil {
                client.conn.cancel()
            } else {
                self?.watchForDisconnect(client)
            }
        }
    }

    private func sendPacket(_ data: Data, to client: Client, isEssential: Bool) {
        if !isEssential && client.inFlightWrites >= 4 {
            return
        }
        client.inFlightWrites += 1
        client.conn.send(content: data, completion: .contentProcessed { err in
            client.inFlightWrites = max(0, client.inFlightWrites - 1)
            if let err = err {
                fputs("[ScreenAR] Send error: \(err)\n", stderr)
                client.conn.cancel()
            }
        })
    }

    private static func framePacket(type: PacketType, tsMs: UInt32, payload: Data) -> Data {
        var header = Data(capacity: 9 + payload.count)
        var lenBE = UInt32(payload.count).bigEndian
        var tsBE = tsMs.bigEndian
        header.append(Data(bytes: &lenBE, count: 4))
        header.append(type.rawValue)
        header.append(Data(bytes: &tsBE, count: 4))
        header.append(payload)
        return header
    }

    // MARK: - Lightweight HTTP server (APK download + JSON info)
    private func handleHttpConnection(_ conn: NWConnection) {
        conn.start(queue: netQueue)
        conn.receive(minimumIncompleteLength: 1, maximumLength: 4096) { [weak self] data, _, _, _ in
            guard let self = self, let data = data, let req = String(data: data, encoding: .utf8) else {
                conn.cancel()
                return
            }
            let firstLine = req.split(separator: "\r\n").first ?? ""
            let parts = firstLine.split(separator: " ")
            let path = parts.count >= 2 ? String(parts[1]) : "/"

            if path == "/info" {
                let body = self.helloData
                self.sendHttp(conn, status: "200 OK", contentType: "application/json", body: body)
            } else if path == "/ScreenAR.apk" {
                if let apkPath = self.apkPath, let apkData = try? Data(contentsOf: URL(fileURLWithPath: apkPath)) {
                    let extra = "Content-Disposition: attachment; filename=\"ScreenAR.apk\"\r\n"
                    self.sendHttp(conn, status: "200 OK", contentType: "application/vnd.android.package-archive", extraHeaders: extra, body: apkData)
                } else {
                    let msg = Data("APK not built yet. Build android/ first.".utf8)
                    self.sendHttp(conn, status: "404 Not Found", contentType: "text/plain; charset=utf-8", body: msg)
                }
            } else {
                let hasApk = (self.apkPath != nil && FileManager.default.fileExists(atPath: self.apkPath!))
                let apkBtn = hasApk
                    ? "<a class='btn' href='/ScreenAR.apk'>Завантажити ScreenAR.apk</a>"
                    : "<p class='muted'>APK ще збирається... Оновіть сторінку після збірки.</p>"
                let html = """
                <!doctype html><html lang="uk"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <title>ScreenAR — Підключення</title>
                <style>
                  body{font-family:-apple-system,system-ui,sans-serif;background:#0e1116;color:#f0f6fc;display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0;padding:20px;box-sizing:border-box}
                  .card{max-width:420px;width:100%;background:#161b22;border:1px solid #30363d;border-radius:16px;padding:28px;text-align:center}
                  h1{margin:0 0 8px;font-size:24px} .muted{color:#8b949e;font-size:14px}
                  .btn{display:block;margin:20px 0;padding:16px;background:#238636;color:#fff;text-decoration:none;border-radius:12px;font-weight:700;font-size:17px}
                  code{background:#0d1117;padding:4px 8px;border-radius:6px;font-size:13px}
                </style></head><body><div class="card">
                  <h1>ScreenAR</h1>
                  <p class="muted">Ноутбук: <code>\(self.helloPayload.name)</code> · \(self.helloPayload.width)×\(self.helloPayload.height)</p>
                  \(apkBtn)
                  <p class="muted">Після встановлення просто відкрийте <b>ScreenAR</b> — додаток знайде цей ноутбук автоматично по Wi-Fi.</p>
                </div></body></html>
                """
                self.sendHttp(conn, status: "200 OK", contentType: "text/html; charset=utf-8", body: Data(html.utf8))
            }
        }
    }

    private func sendHttp(_ conn: NWConnection, status: String, contentType: String, extraHeaders: String = "", body: Data) {
        let header = "HTTP/1.1 \(status)\r\nContent-Type: \(contentType)\r\nContent-Length: \(body.count)\r\n\(extraHeaders)Connection: close\r\n\r\n"
        var response = Data(header.utf8)
        response.append(body)
        conn.send(content: response, completion: .contentProcessed { _ in
            conn.cancel()
        })
    }
}

// MARK: - LAN IP Detection + Built-in CoreImage Terminal QR Renderer
enum LanUtils {
    /// Finds the best local IPv4 address (prioritizing `bridge100` Hotspot, then `en0` Wi-Fi, then `en*`).
    static func preferredIPv4() -> String {
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let firstAddr = ifaddr else { return "127.0.0.1" }
        defer { freeifaddrs(ifaddr) }

        var candidates: [(iface: String, ip: String, priority: Int)] = []
        var ptr: UnsafeMutablePointer<ifaddrs>? = firstAddr
        while let current = ptr {
            let flags = Int32(current.pointee.ifa_flags)
            let isUp = (flags & (IFF_UP | IFF_RUNNING)) == (IFF_UP | IFF_RUNNING)
            let isLoopback = (flags & IFF_LOOPBACK) != 0
            if isUp && !isLoopback, let addr = current.pointee.ifa_addr, addr.pointee.sa_family == UInt8(AF_INET) {
                let name = String(cString: current.pointee.ifa_name)
                if !name.hasPrefix("utun") && !name.hasPrefix("awdl") && !name.hasPrefix("llw") {
                    var hostname = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                    if getnameinfo(addr, socklen_t(addr.pointee.sa_len), &hostname, socklen_t(hostname.count), nil, 0, NI_NUMERICHOST) == 0 {
                        let ip = String(cString: hostname)
                        let prio: Int
                        if name == "bridge100" { prio = 0 }
                        else if name == "en0" { prio = 1 }
                        else if name.hasPrefix("en") { prio = 2 }
                        else { prio = 3 }
                        candidates.append((name, ip, prio))
                    }
                }
            }
            ptr = current.pointee.ifa_next
        }
        return candidates.sorted(by: { $0.priority < $1.priority }).first?.ip ?? "127.0.0.1"
    }

    /// Renders a compact Unicode half-block QR code in the terminal using macOS built-in `CIQRCodeGenerator`.
    static func renderTerminalQR(_ text: String) -> String {
        guard let filter = CIFilter(name: "CIQRCodeGenerator") else { return "" }
        filter.setValue(Data(text.utf8), forKey: "inputMessage")
        filter.setValue("M", forKey: "inputCorrectionLevel")
        guard let output = filter.outputImage else { return "" }

        let extent = output.extent.integral
        let w = Int(extent.width)
        let h = Int(extent.height)
        let ctx = CIContext()
        var bitmap = [UInt8](repeating: 255, count: w * h * 4)
        ctx.render(output, toBitmap: &bitmap, rowBytes: w * 4, bounds: extent, format: .RGBA8, colorSpace: CGColorSpaceCreateDeviceRGB())

        // Helper: true = dark module (add 1-module white quiet border)
        func isDark(x: Int, y: Int) -> Bool {
            if x < 0 || y < 0 || x >= w || y >= h { return false }
            // CIImage origin is bottom-left; flip Y for top-down terminal printing
            let fy = h - 1 - y
            return bitmap[(fy * w + x) * 4] < 128
        }

        var lines: [String] = []
        let pad = 1
        var y = -pad
        while y < h + pad {
            var line = "  "
            for x in -pad..<(w + pad) {
                let top = isDark(x: x, y: y)
                let bot = (y + 1 < h + pad) ? isDark(x: x, y: y + 1) : false
                // Invert for dark terminal backgrounds: light modules = filled blocks
                switch (top, bot) {
                case (false, false): line.append("█")
                case (false, true):  line.append("▀")
                case (true, false):  line.append("▄")
                case (true, true):   line.append(" ")
                }
            }
            lines.append(line)
            y += 2
        }
        return lines.joined(separator: "\n")
    }
}
