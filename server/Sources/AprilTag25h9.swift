import Foundation
import CoreGraphics

/// Official AprilTag `tag25h9` encoder verified directly against
/// `third_party/apriltag/tag25h9.c` and `apriltag_to_image()`.
///
/// Grid layout:
/// - `totalWidth = 9` cells (outer 1-cell ring is `#EEEEEE` quiet zone)
/// - `borderWidth = 7` cells (`cells [1..7] x [1..7]`, 1-cell black border)
/// - Inner `5 x 5` data grid (`cells [2..6] x [2..6]`)
enum AprilTag25h9 {
    static let totalWidth = 9
    static let borderWidth = 7
    static let borderStart = 1

    /// First 4 official codes from `tag25h9.c` (IDs 0, 1, 2, 3)
    static let codes: [UInt64] = [
        0x000000000156f1f4, // ID 0 (Top-Left)
        0x0000000001f28cd5, // ID 1 (Top-Right)
        0x00000000016ce32c, // ID 2 (Bottom-Right)
        0x0000000001ea379c  // ID 3 (Bottom-Left)
    ]

    /// Exact `bit_x` and `bit_y` tables from `tag25h9.c` (in [1..5] border-local coordinates)
    static let bitX: [Int] = [
        1, 2, 3, 4, 2, 3, 5, 5, 5, 5,
        4, 4, 5, 4, 3, 2, 4, 3, 1, 1,
        1, 1, 2, 2, 3
    ]
    static let bitY: [Int] = [
        1, 1, 1, 1, 2, 2, 1, 2, 3, 4,
        2, 3, 5, 5, 5, 5, 4, 4, 5, 4,
        3, 2, 4, 3, 3
    ]

    /// Returns a 9x9 boolean grid (`row * 9 + col`, top-left origin) where `true` = light (`#EEEEEE`), `false` = black.
    static func grid(forID id: Int) -> [Bool] {
        precondition(id >= 0 && id < codes.count, "Only IDs 0..3 are configured")
        let code = codes[id]
        var cells = Array(repeating: false, count: totalWidth * totalWidth)

        // Outer 1-cell white quiet zone (ring at x=0, x=8, y=0, y=8)
        for i in 0..<totalWidth {
            cells[0 * totalWidth + i] = true
            cells[(totalWidth - 1) * totalWidth + i] = true
            cells[i * totalWidth + 0] = true
            cells[i * totalWidth + (totalWidth - 1)] = true
        }

        // 25 data bits (matching `apriltag_to_image`: MSB first -> bit i tests (24 - i))
        for i in 0..<25 {
            if (code & (UInt64(1) << (24 - i))) != 0 {
                let gx = bitX[i] + borderStart
                let gy = bitY[i] + borderStart
                cells[gy * totalWidth + gx] = true
            }
        }
        return cells
    }

    /// Renders a crisp 9x9 `CGImage` (upscaled with `.nearest` on CALayer).
    /// Uses `#B8B8B8` (~49% linear luminance, -1.0 EV vs peak white) so phone auto-exposure
    /// in indoor rooms never clips/blooms over the 1-cell black border.
    static func makeCGImage(forID id: Int) -> CGImage? {
        let cells = grid(forID: id)
        var rgba = [UInt8](repeating: 255, count: totalWidth * totalWidth * 4)
        for idx in 0..<cells.count {
            let v: UInt8 = cells[idx] ? 0xB8 : 0x00
            rgba[idx * 4 + 0] = v
            rgba[idx * 4 + 1] = v
            rgba[idx * 4 + 2] = v
            rgba[idx * 4 + 3] = 255
        }
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        let bitmapInfo = CGBitmapInfo(rawValue: CGImageAlphaInfo.premultipliedLast.rawValue)
        guard let provider = CGDataProvider(data: Data(rgba) as CFData) else { return nil }
        return CGImage(
            width: totalWidth,
            height: totalWidth,
            bitsPerComponent: 8,
            bitsPerPixel: 32,
            bytesPerRow: totalWidth * 4,
            space: colorSpace,
            bitmapInfo: bitmapInfo,
            provider: provider,
            decode: nil,
            shouldInterpolate: false,
            intent: .defaultIntent
        )
    }
}
