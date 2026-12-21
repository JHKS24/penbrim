import AppKit
import PenLensSync
import SwiftUI

struct PointerStyle: Equatable {
    enum Shape: String, CaseIterable { case finger, arrow, stick, laser, ring, image }
    var shape: Shape
    var color: UInt32
    var size: CGFloat
    var hotX: CGFloat = 0.5
    var hotY: CGFloat = 0.5

    static let minSize: CGFloat = 0.75
    static let maxSize: CGFloat = 1.75

    func color(forStep step: NSColor) -> NSColor { color == 0 ? step : NSColor(ink: color) }

    static var imageURL: URL {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent(Bundle.main.bundleIdentifier ?? AIEnvironment.serviceName, isDirectory: true)
        return dir.appendingPathComponent("tutor-pointer.png")
    }

    static func load() -> PointerStyle {
        let d = AIEnvironment.defaults
        var shape = Shape(rawValue: d.string(forKey: "tutor.pointer.shape") ?? "") ?? .finger
        if shape == .image && !FileManager.default.fileExists(atPath: imageURL.path) { shape = .finger }
        let size = d.object(forKey: "tutor.pointer.size") as? Double ?? 1
        return PointerStyle(shape: shape, color: UInt32(truncatingIfNeeded: d.integer(forKey: "tutor.pointer.color")),
                            size: min(maxSize, max(minSize, CGFloat(size))),
                            hotX: CGFloat(d.object(forKey: "tutor.pointer.hotX") as? Double ?? 0.5),
                            hotY: CGFloat(d.object(forKey: "tutor.pointer.hotY") as? Double ?? 0.5))
    }

    func save() {
        let d = AIEnvironment.defaults
        d.set(shape.rawValue, forKey: "tutor.pointer.shape"); d.set(Int(color), forKey: "tutor.pointer.color")
        d.set(Double(size), forKey: "tutor.pointer.size"); d.set(Double(hotX), forKey: "tutor.pointer.hotX"); d.set(Double(hotY), forKey: "tutor.pointer.hotY")
        NotificationCenter.default.post(name: PointerStyle.changed, object: nil)
    }

    @MainActor static func keepImage(from url: URL) -> Bool {
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, [kCGImageSourceCreateThumbnailFromImageAlways: true,
                    kCGImageSourceThumbnailMaxPixelSize: 256, kCGImageSourceCreateThumbnailWithTransform: true] as CFDictionary) else { return false }
        let rep = NSBitmapImageRep(cgImage: image)
        guard let png = rep.representation(using: .png, properties: [:]) else { return false }
        do {
            try FileManager.default.createDirectory(at: imageURL.deletingLastPathComponent(), withIntermediateDirectories: true)
            try png.write(to: imageURL, options: .atomic)
            TutorPointer.forget()
            return true
        } catch { return false }
    }

    static let changed = Notification.Name("kr.penlens.tutor-pointer-changed")
}

enum TutorColors {
    private static let light: [UInt32] = [0xFF3A_63C9, 0xFFC2_641A, 0xFF1F_8456, 0xFF7A_4FC4, 0xFFC2_3F69, 0xFF13_808C]
    private static let dark: [UInt32] = [0xFF8E_A9F5, 0xFFF0_A866, 0xFF74_CDA0, 0xFFB9_A0F2, 0xFFF2_9AB7, 0xFF6C_CAD4]
    static func step(_ i: Int, darkPage: Bool = false) -> NSColor {
        let list = darkPage ? dark : light
        return NSColor(ink: list[((i % list.count) + list.count) % list.count])
    }
}

@MainActor
enum TutorPointer {
    enum Mark: String { case text, ink, area }

    static func tip(_ box: CGRect, mark: Mark, shape: PointerStyle.Shape) -> CGPoint {
        if mark == .area { return CGPoint(x: box.midX, y: box.midY) }
        switch shape {
        case .arrow, .stick: return CGPoint(x: box.maxX + 3, y: box.midY)
        case .finger: return CGPoint(x: box.midX, y: box.maxY + 1)
        case .laser, .ring, .image: return CGPoint(x: box.midX, y: box.midY)
        }
    }

    private static var image: CGImage?
    private static var imageStamp: Date?
    static func forget() { image = nil; imageStamp = nil }

    private static func picture() -> CGImage? {
        let url = PointerStyle.imageURL
        let stamp = (try? FileManager.default.attributesOfItem(atPath: url.path)[.modificationDate]) as? Date
        guard stamp != nil else { return nil }
        if image == nil || imageStamp != stamp {
            image = CGImageSourceCreateWithURL(url as CFURL, nil).flatMap { CGImageSourceCreateImageAtIndex($0, 0, nil) }
            imageStamp = stamp
        }
        return image
    }

    private static func edge(_ color: NSColor) -> NSColor {
        let c = color.usingColorSpace(.sRGB) ?? color
        let l = 0.2126 * c.redComponent + 0.7152 * c.greenComponent + 0.0722 * c.blueComponent
        return l > 0.72 ? NSColor(ink: 0xFF3A_3F4A) : .white
    }

    static func draw(_ c: CGContext, _ style: PointerStyle, at p: CGPoint, color: NSColor, tap: CGFloat = 1) {
        let s = style.size
        c.saveGState(); defer { c.restoreGState() }
        if tap < 1 {
            c.setStrokeColor(color.withAlphaComponent((1 - tap) * 0.6).cgColor); c.setLineWidth(2 * s)
            let r = (6 + 18 * tap) * s
            c.strokeEllipse(in: CGRect(x: p.x - r, y: p.y - r, width: 2 * r, height: 2 * r))
        }
        switch style.shape {
        case .arrow: arrow(c, p, color, s)
        case .finger: finger(c, CGPoint(x: p.x, y: p.y + (tap < 1 ? (1 - tap) * 2.5 * s : 0)), color, s)
        case .stick: stick(c, p, color, s)
        case .laser: laser(c, p, color, s)
        case .ring: ring(c, p, color, s)
        case .image:
            guard let img = picture() else { finger(c, p, color, s); return }
            let h = 44 * s, w = h * CGFloat(img.width) / CGFloat(max(1, img.height))
            let r = CGRect(x: p.x - style.hotX * w, y: p.y - style.hotY * h, width: w, height: h)
            c.translateBy(x: 0, y: r.maxY + r.minY); c.scaleBy(x: 1, y: -1)
            c.interpolationQuality = .high
            c.draw(img, in: r)
        }
    }

    private static func outline(_ c: CGContext, _ path: CGPath, _ color: NSColor, _ s: CGFloat) {
        c.saveGState()
        c.setShadow(offset: CGSize(width: 0, height: s), blur: 3 * s, color: NSColor.black.withAlphaComponent(0.27).cgColor)
        c.addPath(path); c.setFillColor(color.cgColor); c.fillPath()
        c.restoreGState()
        c.addPath(path); c.setStrokeColor(edge(color).cgColor); c.setLineWidth(1.5 * s); c.setLineJoin(.round); c.strokePath()
    }

    private static func arrow(_ c: CGContext, _ p: CGPoint, _ color: NSColor, _ s0: CGFloat) {
        let s = s0 * 1.2, x = p.x, y = p.y
        let path = CGMutablePath()
        path.move(to: p)
        for (dx, dy) in [(0, 19), (4.6, 14.8), (8, 22.4), (11.2, 21), (7.8, 13.6), (13.8, 13.6)] as [(CGFloat, CGFloat)] {
            path.addLine(to: CGPoint(x: x + dx * s, y: y + dy * s))
        }
        path.closeSubpath()
        outline(c, path, color, s0)
    }

    private static func finger(_ c: CGContext, _ p: CGPoint, _ color: NSColor, _ s0: CGFloat) {
        let u = s0 * 1.25
        func q(_ x: CGFloat, _ y: CGFloat) -> CGPoint { CGPoint(x: p.x + (x - 8) * u, y: p.y + (y - 1.5) * u) }
        let path = CGMutablePath()
        path.move(to: q(6.5, 3))
        path.addCurve(to: q(8, 1.5), control1: q(6.5, 2.17), control2: q(7.17, 1.5))
        path.addCurve(to: q(9.5, 3), control1: q(8.83, 1.5), control2: q(9.5, 2.17))
        path.addLine(to: q(9.5, 9.3))
        path.addCurve(to: q(11, 8), control1: q(9.5, 8.6), control2: q(10.1, 8))
        path.addCurve(to: q(12.5, 9.3), control1: q(11.9, 8), control2: q(12.5, 8.6))
        path.addLine(to: q(12.5, 10))
        path.addCurve(to: q(14, 8.8), control1: q(12.5, 9.3), control2: q(13.1, 8.8))
        path.addCurve(to: q(15.5, 10.1), control1: q(14.9, 8.8), control2: q(15.5, 9.4))
        path.addLine(to: q(15.5, 10.8))
        path.addCurve(to: q(17, 9.7), control1: q(15.5, 10.2), control2: q(16.1, 9.7))
        path.addCurve(to: q(18.5, 11), control1: q(17.9, 9.7), control2: q(18.5, 10.3))
        path.addLine(to: q(18.5, 15.5))
        path.addCurve(to: q(12.5, 21.5), control1: q(18.5, 19), control2: q(16, 21.5))
        path.addLine(to: q(11, 21.5))
        path.addCurve(to: q(5.9, 19.1), control1: q(8.6, 21.5), control2: q(7.2, 20.6))
        path.addLine(to: q(2.9, 15.6))
        path.addCurve(to: q(3.1, 13.4), control1: q(2.3, 14.9), control2: q(2.4, 13.9))
        path.addCurve(to: q(5.3, 13.6), control1: q(3.8, 12.9), control2: q(4.7, 13))
        path.addLine(to: q(6.5, 14.8))
        path.closeSubpath()
        outline(c, path, color, s0)
        c.setStrokeColor(edge(color).withAlphaComponent(0.8).cgColor); c.setLineWidth(1.1 * s0); c.setLineCap(.round)
        for (x, y0, y1) in [(9.5, 9.6, 12.6), (12.5, 10.3, 12.9), (15.5, 11.1, 13.2)] as [(CGFloat, CGFloat, CGFloat)] {
            c.move(to: q(x, y0)); c.addLine(to: q(x, y1)); c.strokePath()
        }
    }

    private static func stick(_ c: CGContext, _ p: CGPoint, _ color: NSColor, _ s: CGFloat) {
        let len = 46 * s, e = CGPoint(x: p.x + len * 0.8, y: p.y + len * 0.6)
        c.setLineCap(.round)
        c.setStrokeColor(edge(color).cgColor); c.setLineWidth(6.5 * s); c.move(to: p); c.addLine(to: e); c.strokePath()
        c.setStrokeColor(color.cgColor); c.setLineWidth(3.5 * s); c.move(to: p); c.addLine(to: e); c.strokePath()
        c.setStrokeColor(NSColor(ink: 0xFF3A_3F4A).cgColor); c.setLineWidth(5 * s)
        c.move(to: CGPoint(x: p.x + (e.x - p.x) * 0.72, y: p.y + (e.y - p.y) * 0.72)); c.addLine(to: e); c.strokePath()
        let r = 3.2 * s, dot = CGRect(x: p.x - r, y: p.y - r, width: 2 * r, height: 2 * r)
        c.setFillColor(color.cgColor); c.fillEllipse(in: dot)
        c.setStrokeColor(edge(color).cgColor); c.setLineWidth(1.2 * s); c.strokeEllipse(in: dot)
    }

    private static func laser(_ c: CGContext, _ p: CGPoint, _ color: NSColor, _ s: CGFloat) {
        let r = 18 * s
        let colors = [color.withAlphaComponent(0.44).cgColor, color.withAlphaComponent(0.13).cgColor, color.withAlphaComponent(0).cgColor] as CFArray
        if let g = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: colors, locations: [0, 0.45, 1]) {
            c.drawRadialGradient(g, startCenter: p, startRadius: 0, endCenter: p, endRadius: r, options: [])
        }
        let d = 5.5 * s, dot = CGRect(x: p.x - d, y: p.y - d, width: 2 * d, height: 2 * d)
        c.setFillColor(color.cgColor); c.fillEllipse(in: dot)
        c.setStrokeColor(edge(color).cgColor); c.setLineWidth(1.5 * s); c.strokeEllipse(in: dot)
    }

    private static func ring(_ c: CGContext, _ p: CGPoint, _ color: NSColor, _ s: CGFloat) {
        let r = 15 * s, box = CGRect(x: p.x - r, y: p.y - r, width: 2 * r, height: 2 * r)
        c.setStrokeColor(edge(color).withAlphaComponent(0.9).cgColor); c.setLineWidth(5.5 * s); c.strokeEllipse(in: box)
        c.setStrokeColor(color.cgColor); c.setLineWidth(3 * s); c.strokeEllipse(in: box)
        let d = 2.5 * s
        c.setFillColor(color.cgColor); c.fillEllipse(in: CGRect(x: p.x - d, y: p.y - d, width: 2 * d, height: 2 * d))
    }
}

struct PointerPreview: NSViewRepresentable {
    var style: PointerStyle
    var color: NSColor

    func makeNSView(context: Context) -> PreviewView { PreviewView() }
    func updateNSView(_ view: PreviewView, context: Context) { view.style = style; view.color = color; view.needsDisplay = true }

    final class PreviewView: NSView {
        var style = PointerStyle.load()
        var color = TutorColors.step(0)
        override var isFlipped: Bool { true }
        override func draw(_ dirtyRect: NSRect) {
            guard let c = NSGraphicsContext.current?.cgContext else { return }
            let p: CGPoint
            switch style.shape {
            case .arrow: p = CGPoint(x: bounds.width * 0.42, y: bounds.height * 0.2)
            case .finger: p = CGPoint(x: bounds.width * 0.48, y: bounds.height * 0.16)
            case .stick: p = CGPoint(x: bounds.width * 0.32, y: bounds.height * 0.28)
            default: p = CGPoint(x: bounds.midX, y: bounds.midY)
            }
            MainActor.assumeIsolated { TutorPointer.draw(c, style, at: p, color: style.color(forStep: color)) }
        }
    }
}

extension NSImage {
    static func icon(_ name: String, size: CGFloat, tint: NSColor) -> NSImage? {
        guard let data = IconData.named(name) else { return nil }
        return NSImage(size: NSSize(width: size, height: size), flipped: true) { _ in
            guard let c = NSGraphicsContext.current?.cgContext else { return false }
            let scale = size / data.viewport
            for shape in data.shapes {
                let path = IconData.path(shape.d).applying(CGAffineTransform(scaleX: scale, y: scale)).cgPath
                if shape.fill != nil { c.addPath(path); c.setFillColor(tint.cgColor); c.fillPath() }
                if shape.stroke != nil, shape.width > 0 {
                    c.addPath(path); c.setStrokeColor(tint.cgColor); c.setLineWidth(shape.width * scale)
                    c.setLineCap(shape.roundCap ? .round : .butt); c.setLineJoin(shape.roundJoin ? .round : .miter); c.strokePath()
                }
            }
            return true
        }
    }
}
