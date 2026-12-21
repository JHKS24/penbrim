import CoreGraphics
import CoreText
import Foundation

public enum TutorPicture {
    public static func band(width: Int, height: Int) -> Int { min(44, max(22, Int(Float(min(width, height)) * 0.032))) }
    public static func band(_ page: CGImage) -> Int { band(width: page.width, height: page.height) }
    public static func mark(_ page: CGImage, anchors: PageAnchors) -> CGImage? {
        let w = CGFloat(page.width), h = CGFloat(page.height), band = CGFloat(band(page))
        let width = page.width + 2 * Int(band), height = page.height + 2 * Int(band)
        guard let c = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
            space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return nil }
        c.setFillColor(CGColor(gray: 1, alpha: 1)); c.fill(CGRect(x: 0, y: 0, width: width, height: height))
        c.translateBy(x: 0, y: CGFloat(height)); c.scaleBy(x: 1, y: -1)
        c.saveGState(); c.translateBy(x: band, y: band + h); c.scaleBy(x: 1, y: -1)
        c.draw(page, in: CGRect(x: 0, y: 0, width: w, height: h)); c.restoreGState()
        let blue = CGColor(red: 31 / 255, green: 79 / 255, blue: 166 / 255, alpha: 1)
        let pink = CGColor(red: 200 / 255, green: 40 / 255, blue: 110 / 255, alpha: 1)
        let grid = anchors.grid, cw = w / CGFloat(grid.columns), ch = h / CGFloat(grid.rows)
        c.setStrokeColor(CGColor(red: 31 / 255, green: 95 / 255, blue: 191 / 255, alpha: 46 / 255)); c.setLineWidth(max(1, band / 22))
        for i in 1..<grid.columns { let x = band + CGFloat(i) * cw; c.move(to: CGPoint(x: x, y: band)); c.addLine(to: CGPoint(x: x, y: band + h)) }
        for j in 1..<grid.rows { let y = band + CGFloat(j) * ch; c.move(to: CGPoint(x: band, y: y)); c.addLine(to: CGPoint(x: band + w, y: y)) }
        c.strokePath()
        func label(_ text: String, x: CGFloat, y: CGFloat, size: CGFloat, color: CGColor, centered: Bool) {
            let font = CTFontCreateWithName("Helvetica-Bold" as CFString, size, nil)
            let line = CTLineCreateWithAttributedString(NSAttributedString(string: text, attributes: [
                NSAttributedString.Key(kCTFontAttributeName as String): font,
                NSAttributedString.Key(kCTForegroundColorAttributeName as String): color]))
            var ascent: CGFloat = 0, descent: CGFloat = 0
            let tw = CGFloat(CTLineGetTypographicBounds(line, &ascent, &descent, nil))
            c.saveGState(); c.translateBy(x: centered ? x - tw / 2 : x, y: y + (ascent - descent) / 2); c.scaleBy(x: 1, y: -1)
            c.textPosition = .zero; CTLineDraw(line, c); c.restoreGState()
        }
        for i in 0..<grid.columns {
            let x = band + (CGFloat(i) + 0.5) * cw
            label(grid.column(i), x: x, y: band / 2, size: band * 0.58, color: blue, centered: true)
            label(grid.column(i), x: x, y: band + h + band / 2, size: band * 0.58, color: blue, centered: true)
        }
        for j in 0..<grid.rows {
            let y = band + (CGFloat(j) + 0.5) * ch
            label(String(j + 1), x: band / 2, y: y, size: band * 0.58, color: blue, centered: true)
            label(String(j + 1), x: band + w + band / 2, y: y, size: band * 0.58, color: blue, centered: true)
        }
        let size = max(14, min(w, h) * 0.016), pad = max(3, w * 0.004)
        for a in anchors.written {
            let r = a.region
            let box = CGRect(x: band + CGFloat(r.left) * w - pad, y: band + CGFloat(r.top) * h - pad,
                width: CGFloat(r.right - r.left) * w + 2 * pad, height: CGFloat(r.bottom - r.top) * h + 2 * pad)
            c.setStrokeColor(pink); c.setLineWidth(max(2, w / 600))
            c.addPath(CGPath(roundedRect: box, cornerWidth: pad, cornerHeight: pad, transform: nil)); c.strokePath()
            let font = CTFontCreateWithName("Helvetica-Bold" as CFString, size, nil)
            let line = CTLineCreateWithAttributedString(NSAttributedString(string: a.id, attributes: [NSAttributedString.Key(kCTFontAttributeName as String): font]))
            let tw = CGFloat(CTLineGetTypographicBounds(line, nil, nil, nil)) + 2 * pad, th = size + pad
            let top = box.minY - th >= 0 ? box.minY - th : box.minY
            let tab = CGRect(x: box.minX, y: top, width: tw, height: th)
            c.setFillColor(pink); c.addPath(CGPath(roundedRect: tab, cornerWidth: pad, cornerHeight: pad, transform: nil)); c.fillPath()
            label(a.id, x: box.minX + pad, y: top + th / 2, size: size, color: CGColor(gray: 1, alpha: 1), centered: false)
        }
        return c.makeImage()
    }
}
