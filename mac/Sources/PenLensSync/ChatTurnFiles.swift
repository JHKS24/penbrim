import Foundation
import ImageIO

public struct ChatTurnFile: Codable, Sendable, Equatable {
    public let kind: String
    public let name: String
    public let file: String
    private let originalName: String?
    public init(kind: String, name: String, file: String) {
        self.init(kind: kind, name: name, file: file, limit: 120)
    }
    private init(kind: String, name: String, file: String, limit: Int) {
        self.kind = kind; self.file = file
        var units = name.utf16.prefix(limit)
        if let last = units.last, (0xd800...0xdbff).contains(last) { units = units.dropLast() }
        let label = String(decoding: units, as: UTF16.self)
        let clean = String(label.unicodeScalars.map { scalar -> Character in
            scalar == "/" || scalar == "\\" || CharacterSet.controlCharacters.contains(scalar) ? "_" : Character(scalar)
        })
        self.name = clean.isEmpty || clean == "." || clean == ".." ? "attachment" : clean
        originalName = self.name == label ? nil : label
    }
    static let prefix = "penlens-ai-file-"
    static func safeFile(_ file: String) -> Bool {
        NoteLibrary.isAttachmentName(file) && file.chatMatches("penlens-ai-file-[A-Za-z0-9_-]+-[1-9][0-9]*[.][a-z0-9]{1,16}\\z")
    }
    var valid: Bool {
        ["picture", "pdf", "text"].contains(kind) && Self.safeFile(file)
    }
    static func wire(_ files: [Self]?) -> String? {
        let rows = (files ?? []).filter(\.valid).map { item in
            var name = ""
            for scalar in (item.originalName ?? item.name).unicodeScalars {
                switch scalar {
                case "\"": name += "\\\""
                case "\\": name += "\\\\"
                case "\u{8}": name += "\\b"
                case "\u{c}": name += "\\f"
                case "\n": name += "\\n"
                case "\r": name += "\\r"
                case "\t": name += "\\t"
                case "\u{0}"..."\u{1f}": name += String(format: "\\u%04x", scalar.value)
                default: name.unicodeScalars.append(scalar)
                }
            }
            return #"{"f":"\#(item.file)","k":"\#(item.kind)","n":"\#(name)"}"#
        }
        return rows.isEmpty ? nil : "[" + rows.joined(separator: ",") + "]"
    }
    static func readWire(_ value: String?, preserve: (String) -> Void = { _ in }) -> [Self]? {
        guard let value else { return nil }
        guard let rows = (try? JSONSerialization.jsonObject(with: Data(value.utf8))) as? [Any] else {
            preserve(value); return nil
        }
        var keepOriginal = false
        let files = rows.compactMap { raw -> Self? in
            guard let row = raw as? [String: Any], let kind = row["k"] as? String, let file = row["f"] as? String else { return nil }
            let name = row["n"] as? String
            if name == nil || name!.utf16.count > 1000 { keepOriginal = true }
            let item = Self(kind: kind, name: name ?? file, file: file, limit: 1000)
            return item.valid ? item : nil
        }
        if keepOriginal || files.count != rows.count { preserve(value) }
        return files.isEmpty ? nil : files
    }
}

struct ChatFileItem: Sendable {
    let kind: String
    let name: String
    let ext: String
    let bytes: Data
}

struct ChatPreparedAttachments: Sendable {
    var pictures: [String] = []
    var files: [(name: String, data: Data)] = []
    var texts: [(name: String, text: String)] = []
    var kept: [ChatFileItem] = []

    static func prepare(_ list: [ChatAttachment]) async throws -> Self {
        let work = Task.detached(priority: .userInitiated) { try load(list) }
        return try await withTaskCancellationHandler { try await work.value } onCancel: { work.cancel() }
    }
    private static func load(_ list: [ChatAttachment]) throws -> Self {
        func read(_ item: ChatAttachment, limit: Int) throws -> Data {
            guard item.url.isFileURL, let size = try? item.url.resourceValues(forKeys: [.fileSizeKey]).fileSize,
                  size > 0, size <= limit else { throw ChatProblem("\(item.name): 파일 크기를 확인해 주세요.") }
            let data = try Data(contentsOf: item.url)
            guard !data.isEmpty, data.count <= limit else { throw ChatProblem("\(item.name): 파일 크기를 확인해 주세요.") }
            return data
        }
        var result = Self()
        for item in list {
            try Task.checkCancellation()
            let bytes: Data, fallback: String, kind: String
            switch item.kind {
            case .picture:
                let data = try read(item, limit: 40 * 1024 * 1024)
                guard let source = CGImageSourceCreateWithData(data as CFData, nil),
                      let image = CGImageSourceCreateImageAtIndex(source, 0, [kCGImageSourceShouldCache: false] as CFDictionary) else {
                    throw ChatProblem("\(item.name): 사진을 읽지 못했어요.")
                }
                let jpeg = try ChatRequestBuilder.jpeg(image, edge: Double(ChatLimits.pictureEdge))
                result.pictures.append(jpeg)
                bytes = Data(base64Encoded: jpeg)!; fallback = "jpg"; kind = "picture"
            case .pdf:
                bytes = try read(item, limit: 30 * 1024 * 1024); fallback = "pdf"; kind = "pdf"
                result.files.append((item.name, bytes))
            case .text:
                bytes = try read(item, limit: 2 * 1024 * 1024); kind = "text"
                guard let text = String(data: bytes, encoding: .utf8) else { throw ChatProblem("\(item.name): UTF-8 텍스트가 아니라서 보낼 수 없어요.") }
                result.texts.append((item.name, String(text.prefix(ChatLimits.textCharacters))))
                fallback = "txt"
            }
            let sourceExtension = item.url.pathExtension.lowercased()
            let ext = sourceExtension.chatMatches("[a-z0-9]{1,16}\\z") ? sourceExtension : fallback
            result.kept.append(ChatFileItem(kind: kind, name: item.name, ext: ext, bytes: bytes))
        }
        return result
    }

    struct Staged: Sendable { let descriptor: ChatTurnFile; let url: URL }
    static func stage(_ items: [ChatFileItem], turnID: String, in folder: URL) -> [Staged] {
        guard turnID.chatMatches("[A-Za-z0-9_-]{1,160}"),
              (try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])) != nil else { return [] }
        return items.enumerated().compactMap { index, item in
            guard !Task.isCancelled else { return nil }
            let name = "\(ChatTurnFile.prefix)\(turnID)-\(index + 1).\(item.ext)"
            let descriptor = ChatTurnFile(kind: item.kind, name: item.name, file: name)
            guard descriptor.valid else { return nil }
            let url = folder.appending(path: name)
            do {
                try NoteFiles.atomic(item.bytes, to: url)
                return Staged(descriptor: descriptor, url: url)
            } catch { return nil }
        }
    }
}
