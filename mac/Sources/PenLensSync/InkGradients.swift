import CoreGraphics
import Foundation

public enum InkGradients {
    public static let period: CGFloat = 0.5
    public static let ids = Array(1...8)
    private static let palettes: [[UInt32]] = [
        [0xFFFF3B30, 0xFFFF9500, 0xFFFFCC00, 0xFF34C759, 0xFF0A84FF, 0xFF5856D6, 0xFFAF52DE],
        [0xFFFFB3BA, 0xFFFFDFBA, 0xFFFFF5BA, 0xFFBAFFC9, 0xFFBAE1FF, 0xFFD7BAFF],
        [0xFF4A90E2, 0xFFF06292, 0xFFFFD54F],
        [0xFFF48FB1, 0xFFFFAB91],
        [0xFF7E57C2, 0xFF81D4FA],
        [0xFF8E24AA, 0xFFE53935, 0xFFFB8C00],
        [0xFFFDD835, 0xFFC0CA33],
        [0xFFA5D6A7, 0xFF90CAF9, 0xFFCE93D8]
    ]

    public static func stops(_ id: Int) -> [UInt32] { ids.contains(id) ? palettes[id - 1] : [] }
    public static func first(_ id: Int) -> UInt32 { stops(id).first ?? 0 }

    public static func color(_ id: Int, distance: CGFloat) -> UInt32 {
        let stops = stops(id)
        guard !stops.isEmpty else { return 0 }
        let distance = Float(distance)
        guard distance.isFinite else { return stops[0] }
        var t = (distance / Float(period)).truncatingRemainder(dividingBy: 2)
        if t < 0 { t += 2 }
        if t > 1 { t = 2 - t }
        let position = t * Float(stops.count - 1)
        let i = min(Int(position), stops.count - 2), f = position - Float(i)
        var color: UInt32 = 0
        for shift in [24, 16, 8, 0] {
            let a = Int((stops[i] >> shift) & 255), b = Int((stops[i + 1] >> shift) & 255)
            let channel = Float(a) + Float(b - a) * f
            color |= UInt32(floor(channel + 0.5)) << shift
        }
        return color
    }

    public static func distances(_ stroke: InkStroke, aspect: CGFloat) -> [CGFloat] {
        let a = aspect.isFinite && aspect > 0 ? Float(aspect) : 1
        var result = [CGFloat](repeating: 0, count: stroke.points.count)
        guard result.count > 1 else { return result }
        var distance: Float = 0
        for i in 1..<result.count {
            let dx = stroke.points[i].x - stroke.points[i - 1].x
            let dy = (stroke.points[i].y - stroke.points[i - 1].y) / a
            distance += sqrt(dx * dx + dy * dy)
            result[i] = CGFloat(distance)
        }
        return result
    }
}
