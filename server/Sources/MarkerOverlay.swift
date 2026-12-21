import Foundation
import AppKit
import QuartzCore

/// Exact normalized `[0..1] x [0..1]` top-left coordinates of a marker's 7x7 black border
/// on the captured display. Sent to the Android client in the TCP Hello packet so homography
/// matches any screen resolution, aspect ratio, or marker size with zero hardcoded constants.
struct MarkerSpec: Codable {
    let id: Int
    let x0: Double // Left edge of 7x7 black border (normalized [0..1])
    let y0: Double // Top edge of 7x7 black border (normalized [0..1], top-left origin)
    let x1: Double // Right edge of 7x7 black border
    let y1: Double // Bottom edge of 7x7 black border
}

final class MarkerOverlayController {
    private var panel: NSPanel?
    private(set) var markerSpecs: [MarkerSpec] = []

    /// Creates a transparent, click-through overlay spanning `screen` with 4 AprilTag `tag25h9`
    /// markers in the corners. Note: `ScreenCaptureKit` ignores `NSWindow.sharingType = .none`
    /// on macOS 15+, so exclusion is done via `SCContentFilter(excludingApplications: [self])`.
    func show(on screen: NSScreen, markerSizePt: CGFloat = 108.0, insetPt: CGFloat = 12.0, visible: Bool = true) {
        let frame = screen.frame
        let screenW = frame.width
        let screenH = frame.height

        // Snap cell size to integer points so every AprilTag cell is razor-sharp on Retina
        let cellPt = max(4.0, (markerSizePt / CGFloat(AprilTag25h9.totalWidth)).rounded())
        let totalPt = cellPt * CGFloat(AprilTag25h9.totalWidth)

        // Corner positions in AppKit bottom-left coordinates (relative to window bounds)
        // ID 0: Top-Left, ID 1: Top-Right, ID 2: Bottom-Right, ID 3: Bottom-Left
        let placements: [(id: Int, x: CGFloat, yBottomUp: CGFloat)] = [
            (0, insetPt, screenH - insetPt - totalPt),
            (1, screenW - insetPt - totalPt, screenH - insetPt - totalPt),
            (2, screenW - insetPt - totalPt, insetPt),
            (3, insetPt, insetPt)
        ]

        // Compute exact top-left normalized coordinates of each marker's 7x7 black border
        markerSpecs = placements.map { p in
            let topLeftY = screenH - (p.yBottomUp + totalPt)
            let bx0 = p.x + cellPt
            let by0 = topLeftY + cellPt
            let bx1 = p.x + cellPt * CGFloat(AprilTag25h9.totalWidth - 1)
            let by1 = topLeftY + cellPt * CGFloat(AprilTag25h9.totalWidth - 1)
            return MarkerSpec(
                id: p.id,
                x0: Double(bx0 / screenW),
                y0: Double(by0 / screenH),
                x1: Double(bx1 / screenW),
                y1: Double(by1 / screenH)
            )
        }

        guard visible else { return }

        let overlay = NSPanel(
            contentRect: frame,
            styleMask: [.borderless, .nonactivatingPanel],
            backing: .buffered,
            defer: false
        )
        overlay.isOpaque = false
        overlay.backgroundColor = .clear
        overlay.hasShadow = false
        overlay.ignoresMouseEvents = true
        overlay.level = .screenSaver
        overlay.sharingType = .none
        overlay.collectionBehavior = [
            .canJoinAllSpaces,
            .fullScreenAuxiliary,
            .stationary,
            .ignoresCycle
        ]

        let rootView = NSView(frame: NSRect(origin: .zero, size: frame.size))
        rootView.wantsLayer = true
        rootView.layer?.backgroundColor = NSColor.clear.cgColor

        for p in placements {
            guard let cgImg = AprilTag25h9.makeCGImage(forID: p.id) else { continue }
            let layer = CALayer()
            layer.frame = CGRect(x: p.x, y: p.yBottomUp, width: totalPt, height: totalPt)
            layer.contents = cgImg
            layer.magnificationFilter = .nearest
            layer.minificationFilter = .nearest
            layer.contentsGravity = .resize
            layer.contentsScale = screen.backingScaleFactor
            rootView.layer?.addSublayer(layer)
        }

        overlay.contentView = rootView
        overlay.orderFrontRegardless()
        self.panel = overlay
    }

    func hide() {
        panel?.orderOut(nil)
        panel = nil
    }
}
