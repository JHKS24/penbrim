import Foundation

/// Added for Penbrim: a math list typeset as one line in a colour, from outside the package.
public enum PenbrimTypeset {
    public static func line(_ list: MTMathList, font: MTFont, display: Bool, color: MTColor) -> MTMathListDisplay? {
        guard let d = MTTypesetter.createLineForMathList(list, font: font, style: display ? .display : .text) else { return nil }
        d.textColor = color
        d.position = .zero
        return d
    }
}
