import Foundation

public struct NoteStyle: Sendable, Equatable {
    public var template: PaperTemplate
    public var size: PaperSize
    public var color: UInt32?
    public var layout: NoteLayout?

    public init(template: PaperTemplate = .PLAIN, size: PaperSize = .PORTRAIT, color: UInt32? = nil, layout: NoteLayout? = nil) {
        self.template = template; self.size = size; self.color = color; self.layout = layout
    }

    public static let attachmentNames: Set<String> = [
        "penlens-note-paper-v1.txt", "penlens-note-size-v1.txt", "penlens-note-color-v1.txt", "penlens-note-layout-v1.txt",
    ]

    public static func onlyPaper(_ names: [String]) -> Bool { names.allSatisfy(attachmentNames.contains) }

    static func colorData(_ color: UInt32?) -> Data? {
        color.map { Data(String(format: "v1:#%06X\n", $0 & 0xFFFFFF).utf8) }
    }
    var attachments: [(String, Data?)] {
        var result: [(String, Data?)] = [
            ("penlens-note-paper-v1.txt", Data("v1:\(template.rawValue)\n".utf8)),
            ("penlens-note-size-v1.txt", Data("v1:\(size.rawValue)\n".utf8))]
        if let color { result.append(("penlens-note-color-v1.txt", Self.colorData(color))) }
        if let layout { result.append(("penlens-note-layout-v1.txt", Data("v1:\(layout.rawValue)\n".utf8))) }
        return result
    }
}
