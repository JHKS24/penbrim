import Foundation

public enum NoteColors {
    private static let key = "kr.penlens.dark-page"

    public static func dark(_ argb: UInt32) -> UInt32 {
        let a = argb >> 24
        let r = Double((argb >> 16) & 0xFF) / 255, g = Double((argb >> 8) & 0xFF) / 255, b = Double(argb & 0xFF) / 255
        let high = max(r, g, b), low = min(r, g, b)
        let l = (high + low) / 2, turned = 1 - l
        func channel(_ v: Double) -> UInt32 { UInt32((min(max(v, 0), 1) * 255 + 0.5).rounded(.down)) }
        guard high - low >= 1e-6 else {
            let v = channel(turned)
            return (a << 24) | (v << 16) | (v << 8) | v
        }
        let d = high - low
        let s = l > 0.5 ? d / (2 - high - low) : d / (high + low)
        var h: Double
        if high == r { h = ((g - b) / d + (g < b ? 6 : 0)) / 6 }
        else if high == g { h = ((b - r) / d + 2) / 6 }
        else { h = ((r - g) / d + 4) / 6 }
        let q = turned < 0.5 ? turned * (1 + s) : turned + s - turned * s
        let p = 2 * turned - q
        func hue(_ at: Double) -> Double {
            let t = at < 0 ? at + 1 : (at > 1 ? at - 1 : at)
            if t < 1.0 / 6 { return p + (q - p) * 6 * t }
            if t < 0.5 { return q }
            if t < 2.0 / 3 { return p + (q - p) * (2.0 / 3 - t) * 6 }
            return p
        }
        h = h.isFinite ? h : 0
        return (a << 24) | (channel(hue(h + 1.0 / 3)) << 16) | (channel(hue(h)) << 8) | channel(hue(h - 1.0 / 3))
    }

    public static func darkPixel(_ argb: UInt32) -> UInt32 {
        let r = Int((argb >> 16) & 255), g = Int((argb >> 8) & 255), b = Int(argb & 255)
        let shift = 255 - max(r, g, b) - min(r, g, b)
        return (argb & 0xFF00_0000) | (UInt32(r + shift) << 16) | (UInt32(g + shift) << 8) | UInt32(b + shift)
    }

    static func darkPixels(_ bytes: UnsafeMutablePointer<UInt8>, width: Int, height: Int, bytesPerRow: Int) {
        for y in 0..<height {
            let row = bytes.advanced(by: y * bytesPerRow)
            for x in 0..<width {
                let p = row.advanced(by: x * 4)
                let r = Int(p[0]), g = Int(p[1]), b = Int(p[2])
                let shift = Int(p[3]) - max(r, g, b) - min(r, g, b)
                p[0] = UInt8(r + shift); p[1] = UInt8(g + shift); p[2] = UInt8(b + shift)
            }
        }
    }

    public static func shown(_ argb: UInt32, dark: Bool) -> UInt32 { dark ? Self.dark(argb) : argb }

    public static var active: Bool { (Thread.current.threadDictionary[key] as? Bool) == true }

    public static func drawing<T>(dark: Bool, _ body: () throws -> T) rethrows -> T {
        let before = Thread.current.threadDictionary[key]
        Thread.current.threadDictionary[key] = dark
        defer { Thread.current.threadDictionary[key] = before }
        return try body()
    }
}
