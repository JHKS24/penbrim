import AppKit

let out = URL(fileURLWithPath: CommandLine.arguments[1])
try? FileManager.default.createDirectory(at: out, withIntermediateDirectories: true)

func color(_ hex: UInt32) -> CGColor {
    CGColor(srgbRed: CGFloat((hex >> 16) & 255) / 255, green: CGFloat((hex >> 8) & 255) / 255, blue: CGFloat(hex & 255) / 255, alpha: 1)
}

func draw(_ px: Int) -> Data {
    let c = CGContext(data: nil, width: px, height: px, bitsPerComponent: 8, bytesPerRow: 0,
                      space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
    let s = CGFloat(px) / 1024
    c.translateBy(x: 0, y: CGFloat(px)); c.scaleBy(x: s, y: -s)
    let body = CGRect(x: 100, y: 100, width: 824, height: 824)
    c.saveGState()
    c.setShadow(offset: CGSize(width: 0, height: 10), blur: 20, color: CGColor(gray: 0, alpha: 0.28))
    c.addPath(CGPath(roundedRect: body, cornerWidth: 824 * 26 / 188, cornerHeight: 824 * 26 / 188, transform: nil))
    c.setFillColor(color(0x262626)); c.fillPath()
    c.restoreGState()
    c.translateBy(x: 100, y: 100); c.scaleBy(x: 824 / 188, y: 824 / 188)
    c.setLineCap(.round)
    let paper = CGMutablePath()
    paper.move(to: CGPoint(x: 52, y: 52)); paper.addLine(to: CGPoint(x: 102, y: 52))
    paper.addLine(to: CGPoint(x: 136, y: 86)); paper.addLine(to: CGPoint(x: 136, y: 136))
    paper.addLine(to: CGPoint(x: 52, y: 136)); paper.closeSubpath()
    c.addPath(paper); c.setLineJoin(.round); c.setStrokeColor(color(0xFFFFFF)); c.setLineWidth(8); c.strokePath()
    c.move(to: CGPoint(x: 68, y: 120)); c.addLine(to: CGPoint(x: 118, y: 70)); c.strokePath()
    return NSBitmapImageRep(cgImage: c.makeImage()!).representation(using: .png, properties: [:])!
}

for base in [16, 32, 128, 256, 512] {
    try draw(base).write(to: out.appending(path: "icon_\(base)x\(base).png"))
    try draw(base * 2).write(to: out.appending(path: "icon_\(base)x\(base)@2x.png"))
}
