import CoreGraphics
import Foundation

public struct InkPoint: Sendable, Equatable {
    public let x: Float, y: Float, pressure: Float

    public init(x: Float, y: Float, pressure: Float) {
        self.x = x; self.y = y; self.pressure = pressure
    }
}

public struct InkStroke: Sendable, Equatable {
    public enum Tool: String, Sendable { case pen = "PEN", highlighter = "HIGHLIGHTER", eraser = "ERASER", select = "SELECT",
                                         areaEraser = "AREA_ERASER", lasso = "LASSO", text = "TEXT" }
    public enum Brush: String, Sendable { case ballpoint = "BALLPOINT", fountain = "FOUNTAIN", pencil = "PENCIL",
                                          brush = "BRUSH", calligraphy = "CALLIGRAPHY" }
    public let tool: Tool
    public let color: UInt32
    public let width: Float
    public let points: [InkPoint]
    public let brush: Brush
    public let at: Int64
    public let gradient: Int

    public init(tool: Tool, color: UInt32, width: Float, points: [InkPoint], brush: Brush = .ballpoint, at: Int64 = 0, gradient: Int = 0) {
        self.tool = tool; self.color = color; self.width = width; self.points = points; self.brush = brush; self.at = max(at, 0); self.gradient = gradient
    }
}

public enum Ink {
    static let plainLimit = 16 << 20

    static func row(_ stroke: InkStroke, compact: Bool) -> Data {
        let points = stroke.points.map {
            "[\(TabletJSON.number($0.x, compact: compact)),\(TabletJSON.number($0.y, compact: compact)),\(TabletJSON.number($0.pressure, compact: compact))]"
        }.joined(separator: ",")
        let named = stroke.gradient != 0 || stroke.at > 0 || !(stroke.tool == .highlighter || stroke.brush == .ballpoint)
        let brush = named ? ",\"\(stroke.tool == .highlighter ? InkStroke.Brush.ballpoint.rawValue : stroke.brush.rawValue)\"" : ""
        let time = stroke.at > 0 || stroke.gradient != 0 ? ",\(stroke.at)" : ""
        let gradient = stroke.gradient != 0 ? ",\(stroke.gradient)" : ""
        let row = "[\"\(stroke.tool.rawValue)\",\(Int32(bitPattern: stroke.color)),\(TabletJSON.number(stroke.width, compact: compact)),[\(points)]\(brush)\(time)\(gradient)]"
        return Data(row.utf8)
    }

    public static func encode(_ strokes: [InkStroke]) -> Data {
        func encodeRows(compact: Bool) -> Data? {
            var data = Data([0x5B])
            for (i, stroke) in strokes.enumerated() {
                if i != 0 { data.append(0x2C) }
                data.append(row(stroke, compact: compact))
                if !compact && data.count >= plainLimit { return nil }
            }
            data.append(0x5D)
            return data
        }
        return encodeRows(compact: false) ?? encodeRows(compact: true)!
    }

    public static func decode(_ data: Data) throws -> [InkStroke] {
        guard let rows = try? JSONDecoder().decode([Row].self, from: data) else {
            throw BackupFormatError.damaged(.bak017)
        }
        guard rows.reduce(0, { $0 + $1.stroke.points.count }) <= 2_000_000 else {
            throw BackupFormatError.damaged(.bak020)
        }
        return rows.map(\.stroke)
    }

    private struct Row: Decodable {
        let stroke: InkStroke
        init(from decoder: Decoder) throws {
            var row = try decoder.unkeyedContainer()
            guard let tool = InkStroke.Tool(rawValue: try row.decode(String.self)) else {
                throw BackupFormatError.damaged(.bak021)
            }
            let color = try row.decode(Int64.self), width = try row.decode(Double.self)
            let points = try row.decode([PointRow].self).map(\.point)
            let brush = (try? row.decode(String.self)).flatMap(InkStroke.Brush.init(rawValue:)) ?? .ballpoint
            let at = row.isAtEnd ? 0 : (try? row.decode(Int64.self)) ?? 0
            let gradient = row.isAtEnd ? 0 : (try? row.decode(Int.self)) ?? 0
            stroke = InkStroke(tool: tool, color: UInt32(truncatingIfNeeded: color), width: Float(width), points: points,
                               brush: brush, at: at, gradient: gradient)
        }
    }

    private struct PointRow: Decodable {
        let point: InkPoint
        init(from decoder: Decoder) throws {
            var row = try decoder.unkeyedContainer()
            point = InkPoint(x: Float(try row.decode(Double.self)), y: Float(try row.decode(Double.self)),
                             pressure: Float(try row.decode(Double.self)))
        }
    }
}

public struct StrokeShape: @unchecked Sendable {
    public let path: CGPath
    public let filled: Bool
    public let lineWidth: CGFloat
    public let bounds: CGRect
    public var gradientRuns: [(shape: StrokeShape, color: UInt32)] = []
}

public enum StrokeRenderer {
    public static let unit: CGFloat = 1000

    static func factor(_ brush: InkStroke.Brush, _ pressure: Float) -> Float {
        switch brush {
        case .ballpoint: pressure
        case .fountain: 0.28 + 1.05 * powf(pressure, 0.85)
        case .pencil: 0.55 + 0.5 * pressure
        case .brush: 0.1 + 1.75 * powf(pressure, 1.25)
        case .calligraphy: 0.55 + 0.45 * pressure
        }
    }

    static let nibX: Float = 0.7071
    static let nibY: Float = -0.7071
    static let fountainX: Float = 0.9781
    static let fountainY: Float = -0.2079
    static let nibThin: Float = 0.42
    static let nibSwing: Float = 0.9

    public static func build(_ stroke: InkStroke, aspect: CGFloat) -> StrokeShape {
        if InkGradients.first(stroke.gradient) != 0 {
            return gradientShape(stroke, aspect: aspect)
        }
        let sy = Float(unit / aspect)
        var xs: [Float] = [], ys: [Float] = [], ps: [Float] = []
        xs.reserveCapacity(stroke.points.count); ys.reserveCapacity(stroke.points.count); ps.reserveCapacity(stroke.points.count)
        let minStep: Float = 0.04
        for p in stroke.points {
            let x = p.x * Float(unit), y = p.y * sy
            if let lx = xs.last, let ly = ys.last, abs(x - lx) < minStep, abs(y - ly) < minStep {
                ps[ps.count - 1] = max(ps[ps.count - 1], p.pressure); continue
            }
            xs.append(x); ys.append(y); ps.append(p.pressure)
        }
        let n = xs.count
        let width = min(max(stroke.width.isFinite ? stroke.width : 0.0025, 0.0001), 0.11) * Float(unit)
        guard n > 0 else { return StrokeShape(path: CGMutablePath(), filled: true, lineWidth: 0, bounds: .null) }
        let highlighter = stroke.tool == .highlighter
        if n == 1 {
            let r = CGFloat(highlighter ? width / 2 : max(0.3, width * factor(stroke.brush, ps[0]) / 2))
            let box = CGRect(x: CGFloat(xs[0]) - r, y: CGFloat(ys[0]) - r, width: 2 * r, height: 2 * r)
            return StrokeShape(path: CGPath(ellipseIn: box, transform: nil), filled: true, lineWidth: 0, bounds: box)
        }
        smooth(&xs, &ys)
        let uniform = highlighter || (stroke.brush == .ballpoint && ps.allSatisfy { $0 == ps[0] })
        if uniform {
            let w = CGFloat(highlighter ? width : max(0.3, width * factor(stroke.brush, ps[0])))
            let path = CGMutablePath()
            path.move(to: pt(xs[0], ys[0]))
            for i in 1..<(n - 1) {
                path.addQuadCurve(to: pt((xs[i] + xs[i + 1]) / 2, (ys[i] + ys[i + 1]) / 2), control: pt(xs[i], ys[i]))
            }
            path.addLine(to: pt(xs[n - 1], ys[n - 1]))
            return StrokeShape(path: path, filled: false, lineWidth: w, bounds: path.boundingBoxOfPath.insetBy(dx: -w, dy: -w))
        }
        let path = outline(xs, ys, ps, width, stroke.brush)
        return StrokeShape(path: path, filled: true, lineWidth: 0, bounds: path.boundingBoxOfPath)
    }

    private static func gradientShape(_ stroke: InkStroke, aspect: CGFloat) -> StrokeShape {
        let plain = InkStroke(tool: stroke.tool, color: stroke.color, width: stroke.width, points: stroke.points,
                              brush: stroke.brush, at: stroke.at)
        var shape = build(plain, aspect: aspect)
        guard !stroke.points.isEmpty else { return shape }
        let distances = InkGradients.distances(stroke, aspect: aspect)
        let sy = Float(unit / aspect)
        var xs: [Float] = [], ys: [Float] = [], ps: [Float] = [], ds: [CGFloat] = []
        for (i, p) in stroke.points.enumerated() {
            let x = p.x * Float(unit), y = p.y * sy
            if let lx = xs.last, let ly = ys.last, abs(x - lx) < 0.04, abs(y - ly) < 0.04 {
                ps[ps.count - 1] = max(ps[ps.count - 1], p.pressure); continue
            }
            xs.append(x); ys.append(y); ps.append(p.pressure); ds.append(distances[i])
        }
        guard xs.count > 1 else {
            shape.gradientRuns = [(shape, InkGradients.first(stroke.gradient))]
            return shape
        }
        smooth(&xs, &ys)
        let width = min(max(stroke.width.isFinite ? stroke.width : 0.0025, 0.0001), 0.11) * Float(unit)
        let ws = stroke.tool == .highlighter ? [Float](repeating: width, count: xs.count)
            : widths(xs, ys, ps, width, stroke.brush)
        for i in 1..<xs.count {
            let steps = max(1, Int(min(512, ceil((ds[i] - ds[i - 1]) / 0.004))))
            for j in 0..<steps {
                let a = Float(j) / Float(steps), b = Float(j + 1) / Float(steps)
                func point(_ t: Float) -> InkPoint {
                    InkPoint(x: (xs[i - 1] + (xs[i] - xs[i - 1]) * t) / Float(unit),
                             y: (ys[i - 1] + (ys[i] - ys[i - 1]) * t) / sy,
                             pressure: (ws[i - 1] + (ws[i] - ws[i - 1]) * t) / width)
                }
                let run = InkStroke(tool: stroke.tool, color: stroke.color, width: width / Float(unit),
                                    points: [point(a), point(b)])
                let distance = ds[i - 1] + (ds[i] - ds[i - 1]) * CGFloat((a + b) / 2)
                shape.gradientRuns.append((build(run, aspect: aspect), InkGradients.color(stroke.gradient, distance: distance)))
            }
        }
        return shape
    }

    static func smooth(_ xs: inout [Float], _ ys: inout [Float]) {
        let n = xs.count
        guard n >= 4 else { return }
        var px = xs[0], py = ys[0]
        for i in 1..<(n - 1) {
            let cx = xs[i], cy = ys[i]
            xs[i] = (px + 2 * cx + xs[i + 1]) / 4
            ys[i] = (py + 2 * cy + ys[i + 1]) / 4
            px = cx; py = cy
        }
    }

    static func widths(_ xs: [Float], _ ys: [Float], _ ps: [Float], _ width: Float, _ brush: InkStroke.Brush) -> [Float] {
        let n = xs.count
        var w = [Float](repeating: 0, count: n)
        for i in 0..<n {
            var f = factor(brush, ps[i])
            if brush == .fountain {
                let a = max(0, i - 1), b = min(n - 1, i + 1)
                let dx = xs[b] - xs[a], dy = ys[b] - ys[a]
                let len = hypotf(dx, dy)
                f *= min(max(1.12 - 0.16 * len / (Float(b - a) * width), 0.7), 1.12)
                if len > 1e-4 { f *= nibThin + nibSwing * abs((dx * fountainY - dy * fountainX) / len) }
            }
            if brush == .brush {
                let edge = Float(min(i, n - 1 - i)), taper: Float = 6
                if edge < taper { f *= 0.35 + 0.65 * (edge / taper) }
            }
            if brush == .calligraphy {
                let a = max(0, i - 1), b = min(n - 1, i + 1)
                let dx = xs[b] - xs[a], dy = ys[b] - ys[a]
                let len = hypotf(dx, dy)
                if len > 1e-4 { f *= min(0.18 + 1.5 * abs((dx * nibY - dy * nibX) / len), 1.7) }
            }
            w[i] = max(0.25, width * f)
        }
        if n > 2 { for i in 1..<(n - 1) { w[i] = (w[i - 1] + 2 * w[i] + w[i + 1]) / 4 } }
        return w
    }

    static func outline(_ xs: [Float], _ ys: [Float], _ ps: [Float], _ width: Float, _ brush: InkStroke.Brush) -> CGPath {
        let n = xs.count
        let w = widths(xs, ys, ps, width, brush)
        var lx = [Float](repeating: 0, count: n), ly = lx, rx = lx, ry = lx
        var discs: [(Float, Float, Float)] = []
        var prevTx: Float = 0, prevTy: Float = 0
        for i in 0..<n {
            let a = max(0, i - 1), b = min(n - 1, i + 1)
            var tx = xs[b] - xs[a], ty = ys[b] - ys[a]
            let len = hypotf(tx, ty)
            if len < 1e-4 { tx = prevTx; ty = prevTy } else { tx /= len; ty /= len }
            let h = w[i] / 2
            lx[i] = xs[i] - ty * h; ly[i] = ys[i] + tx * h
            rx[i] = xs[i] + ty * h; ry[i] = ys[i] - tx * h
            if i > 0 && (tx * prevTx + ty * prevTy) < 0.5 { discs.append((xs[i], ys[i], h)) }
            prevTx = tx; prevTy = ty
        }
        discs.append((xs[0], ys[0], w[0] / 2))
        discs.append((xs[n - 1], ys[n - 1], w[n - 1] / 2))

        let body = CGMutablePath()
        body.move(to: pt(lx[0], ly[0]))
        if n > 2 { for i in 1..<(n - 1) { body.addQuadCurve(to: pt((lx[i] + lx[i + 1]) / 2, (ly[i] + ly[i + 1]) / 2), control: pt(lx[i], ly[i])) } }
        body.addLine(to: pt(lx[n - 1], ly[n - 1]))
        body.addLine(to: pt(rx[n - 1], ry[n - 1]))
        if n > 2 { for i in stride(from: n - 2, through: 1, by: -1) { body.addQuadCurve(to: pt((rx[i] + rx[i - 1]) / 2, (ry[i] + ry[i - 1]) / 2), control: pt(rx[i], ry[i])) } }
        body.addLine(to: pt(rx[0], ry[0]))
        body.closeSubpath()
        let polygon = zip(lx, ly).map { ($0, $1) } + zip(rx, ry).map { ($0, $1) }.reversed()
        var area: Float = 0
        for i in polygon.indices {
            let (x0, y0) = polygon[i], (x1, y1) = polygon[(i + 1) % polygon.count]
            area += x0 * y1 - x1 * y0
        }
        let clockwise = area < 0
        for (x, y, r) in discs {
            body.move(to: pt(x + r, y))
            body.addArc(center: pt(x, y), radius: CGFloat(r), startAngle: 0, endAngle: .pi * 2, clockwise: clockwise)
            body.closeSubpath()
        }
        return body
    }

    static func pt(_ x: Float, _ y: Float) -> CGPoint { CGPoint(x: CGFloat(x), y: CGFloat(y)) }

    public static func draw(_ strokes: [InkStroke], shapes: [StrokeShape], in context: CGContext, rect: CGRect, visible: CGRect? = nil) {
        guard !strokes.isEmpty, !rect.isEmpty else { return }
        context.saveGState()
        context.translateBy(x: rect.minX, y: rect.minY)
        let scale = rect.width / unit
        context.scaleBy(x: scale, y: scale)
        let clip = visible.map { $0.offsetBy(dx: -rect.minX, dy: -rect.minY).applying(CGAffineTransform(scaleX: 1 / scale, y: 1 / scale)) }
        let replay = InkReplay.active
        for (stroke, shape) in zip(strokes, shapes) {
            if let clip, !clip.intersects(shape.bounds) { continue }
            context.saveGState()
            if !shape.gradientRuns.isEmpty {
                context.addPath(shape.path)
                if !shape.filled {
                    context.setLineWidth(shape.lineWidth)
                    context.setLineCap(stroke.tool == .highlighter ? .square : .round)
                    context.setLineJoin(.round)
                    context.replacePathWithStrokedPath()
                }
                context.clip()
                var alpha: CGFloat = stroke.brush == .pencil && stroke.tool != .highlighter ? 216 / 255 : 1
                if InkReplay.ahead(replay, stroke.at) { alpha *= InkReplay.faint }
                context.setAlpha(alpha)
                context.setBlendMode(stroke.tool == .highlighter ? (NoteColors.active ? .screen : .multiply) : .normal)
                context.beginTransparencyLayer(auxiliaryInfo: nil)
            }
            let runs = shape.gradientRuns.isEmpty ? [(shape: shape, color: stroke.color)] : shape.gradientRuns
            for (piece, inkColor) in runs {
                var argb = NoteColors.active ? NoteColors.dark(inkColor) : inkColor
                if shape.gradientRuns.isEmpty && stroke.brush == .pencil && stroke.tool != .highlighter { argb = (argb & 0x00FF_FFFF) | (min(argb >> 24, 0xD8) << 24) }
                if shape.gradientRuns.isEmpty && InkReplay.ahead(replay, stroke.at) {
                    argb = (argb & 0x00FF_FFFF) | (UInt32((CGFloat(argb >> 24) * InkReplay.faint).rounded()) << 24)
                }
                let color = CGColor(srgbRed: CGFloat((argb >> 16) & 0xFF) / 255, green: CGFloat((argb >> 8) & 0xFF) / 255,
                                    blue: CGFloat(argb & 0xFF) / 255, alpha: CGFloat(argb >> 24) / 255)
                context.saveGState()
                context.setBlendMode(shape.gradientRuns.isEmpty && stroke.tool == .highlighter ? (NoteColors.active ? .screen : .multiply) : .normal)
                context.addPath(piece.path)
                if piece.filled {
                    context.setFillColor(color)
                    context.fillPath(using: .winding)
                } else {
                    context.setStrokeColor(color)
                    context.setLineWidth(piece.lineWidth)
                    context.setLineCap(stroke.tool == .highlighter ? .square : .round)
                    context.setLineJoin(.round)
                    context.strokePath()
                }
                context.restoreGState()
            }
            if !shape.gradientRuns.isEmpty { context.endTransparencyLayer() }
            context.restoreGState()
        }
        context.restoreGState()
    }
}
