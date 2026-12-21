import Darwin
import Foundation

enum NoteFiles {
    static let lock = NSRecursiveLock()
    nonisolated(unsafe) private static var safeEdits: [URL: ClosedRange<Int64>] = [:]
    static func editorSafeChange(in folder: URL, from: Int64, to: Int64) {
        lock.withLock {
            let prior = safeEdits[folder]
            safeEdits[folder] = (prior?.upperBound == from ? prior!.lowerBound : from)...to
        }
    }
    static func changedSafely(in folder: URL, from: Int64, to: Int64) -> Bool {
        lock.withLock {
            guard let range = safeEdits[folder] else { return false }
            return range.contains(from) && range.upperBound == to
        }
    }

    static func atomic(_ data: Data, to target: URL) throws {
        let fm = FileManager.default
        let parent = target.deletingLastPathComponent()
        try fm.createDirectory(at: parent, withIntermediateDirectories: true)
        let temporary = parent.appending(path: ".edit-\(UUID().uuidString).tmp")
        defer { try? fm.removeItem(at: temporary) }
        try data.write(to: temporary, options: .withoutOverwriting)
        let handle = try FileHandle(forWritingTo: temporary)
        defer { try? handle.close() }
        try handle.synchronize()
        let result = temporary.withUnsafeFileSystemRepresentation { source in
            target.withUnsafeFileSystemRepresentation { destination in Darwin.rename(source!, destination!) }
        }
        guard result == 0 else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
    }

    static func remove(_ url: URL) throws {
        if FileManager.default.fileExists(atPath: url.path) { try FileManager.default.removeItem(at: url) }
    }
}

struct LocalEdits: Codable {
    var version = 1
    let base: String
    let since: Int64
    var generation: Int64
    var remote: String?
    var remoteDeleted: Bool?

    static let name = "local-edits.json"

    static func exists(in directory: URL) -> Bool {
        FileManager.default.fileExists(atPath: directory.appending(path: name).path)
    }

    static func read(in directory: URL) throws -> LocalEdits? {
        guard exists(in: directory) else { return nil }
        let raw = try Data(contentsOf: directory.appending(path: name))
        guard let record = try? JSONDecoder().decode(Self.self, from: raw), record.version == 1,
              record.base.isLowerHex(count: 64), record.since > 0, record.generation > 0,
              record.remote == nil || record.remote!.isLowerHex(count: 64) else {
            throw NoteEditError(.edt019)
        }
        return record
    }

    func write(in directory: URL) throws {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        try NoteFiles.atomic(encoder.encode(self), to: directory.appending(path: Self.name))
    }
}

public struct NoteEditError: Error, LocalizedError, CustomStringConvertible, Sendable, CodedError {
    public let errorCode: ErrorCode
    public let errorArguments: [String]
    public var description: String { ErrorText.text(errorCode, errorArguments) }
    public var errorDescription: String? { description }
    init(_ errorCode: ErrorCode, _ arguments: String...) { self.errorCode = errorCode; errorArguments = arguments }
}

enum TabletJSON {
    static func quote(_ text: String) -> String {
        String(decoding: (try? JSONSerialization.data(withJSONObject: text, options: .fragmentsAllowed)) ?? Data(#""""#.utf8), as: UTF8.self)
    }

    static func number(_ value: Float, compact: Bool = false) -> String {
        precondition(value.isFinite, "Tablet JSON requires finite numbers")
        if value == 0 { return value.sign == .minus ? "-0" : "0" }
        let spelling = compact ? String(abs(value)) : String(abs(Double(value)))
        let sign = value < 0 ? "-" : ""
        if abs(value) >= 0.001 && abs(value) < 10_000_000 && !spelling.contains("e") {
            return sign + (spelling.hasSuffix(".0") ? String(spelling.dropLast(2)) : spelling)
        }
        let raw = spelling.split(separator: "e")
        let mantissa = String(raw[0])
        let decimal = mantissa.firstIndex(of: ".").map { mantissa.distance(from: mantissa.startIndex, to: $0) } ?? mantissa.count
        let digits = Array(mantissa.filter { $0 != "." })
        let first = digits.firstIndex(where: { $0 != "0" })!
        let exponent = decimal - first - 1 + (raw.count == 2 ? Int(raw[1])! : 0)
        var significant = Array(digits[first...])
        while significant.last == "0" { significant.removeLast() }
        if exponent < -3 || exponent >= 7 {
            let tail = significant.count == 1 ? "0" : String(significant.dropFirst())
            return sign + String(significant[0]) + "." + tail + "E" + String(exponent)
        }
        let point = exponent + 1
        if point <= 0 { return sign + "0." + String(repeating: "0", count: -point) + String(significant) }
        if point >= significant.count { return sign + String(significant) + String(repeating: "0", count: point - significant.count) }
        return sign + String(significant.prefix(point)) + "." + String(significant.dropFirst(point))
    }

    static func array(_ values: [String]) -> String { "[" + values.joined(separator: ",") + "]" }
    static func integers(_ values: [Int]) -> String { array(values.map(String.init)) }
    static func object(_ fields: [(String, String)]) -> String {
        "{" + fields.map { quote($0.0) + ":" + $0.1 }.joined(separator: ",") + "}"
    }
    static func bounds(_ rect: CGRect) -> String {
        array([rect.origin.x, rect.origin.y, rect.origin.x + rect.width, rect.origin.y + rect.height].map { number(Float($0)) })
    }
}

struct NoteAttachments {
    let directory: URL
    var rows: [(name: String, file: String)]

    init(directory: URL, rows: [(name: String, file: String)]) {
        self.directory = directory
        self.rows = rows
    }

    init(_ note: LocalNote, in staging: URL? = nil) throws {
        directory = staging ?? note.directory
        let url = directory.appending(path: "attach.json")
        if !FileManager.default.fileExists(atPath: url.path) { rows = []; return }
        guard let raw = try? Data(contentsOf: url),
              let values = try? JSONSerialization.jsonObject(with: raw) as? [[String: String]] else {
            throw NoteEditError(.edt020)
        }
        var names = Set<Data>(), files = Set<String>()
        rows = try values.map { value in
            guard let name = value["name"], NoteLibrary.isAttachmentName(name),
                  let file = value["file"], let number = Int(file), number >= 0, String(number) == file,
                  names.insert(Data(name.utf8)).inserted, files.insert(file).inserted else {
                throw NoteEditError(.edt020)
            }
            return (name, file)
        }
    }

    func publishStaged(_ changes: [(String, URL)]) throws {
        let fm = FileManager.default, folder = directory.appending(path: "attach")
        try fm.createDirectory(at: folder, withIntermediateDirectories: true)
        let used = (try fm.contentsOfDirectory(atPath: folder.path)).compactMap(Int.init)
        let largest = max(used.max() ?? -1, rows.compactMap { Int($0.file) }.max() ?? -1)
        guard largest < Int.max - changes.count else { throw NoteEditError(.edt021) }
        var updated = rows, made: [URL] = [], obsolete: [URL] = []
        var published = false
        defer { if !published { for url in made { try? fm.removeItem(at: url) } } }
        for (index, change) in changes.enumerated() {
            let (name, source) = change
            guard NoteLibrary.isAttachmentName(name) else { throw NoteEditError(.edt022) }
            if let old = updated.firstIndex(where: { $0.name.utf8.elementsEqual(name.utf8) }) {
                obsolete.append(folder.appending(path: updated.remove(at: old).file))
            }
            let file = String(largest + index + 1), target = folder.appending(path: String(largest + index + 1))
            try fm.moveItem(at: source, to: target)
            made.append(target); updated.append((name, file))
        }
        updated.sort { $0.name.utf8.lexicographicallyPrecedes($1.name.utf8) }
        try NoteFiles.atomic(JSONSerialization.data(withJSONObject: updated.map { ["name": $0.name, "file": $0.file] }, options: .sortedKeys),
                             to: directory.appending(path: "attach.json"))
        published = true
        for url in obsolete { ErrorLog.attempt("edit.obsolete.remove") { try fm.removeItem(at: url) } }
    }

    func publish(_ changes: [(String, Data?)]) throws {
        let folder = directory.appending(path: "attach")
        let fm = FileManager.default
        try fm.createDirectory(at: folder, withIntermediateDirectories: true)
        let used = (try fm.contentsOfDirectory(atPath: folder.path)).compactMap(Int.init)
        let largest = max(used.max() ?? -1, rows.compactMap { Int($0.file) }.max() ?? -1)
        guard largest < Int.max - changes.count else { throw NoteEditError(.edt021) }
        var next = largest + 1
        var updated = rows
        var made: [URL] = [], obsolete: [URL] = []
        var published = false
        defer { if !published { for url in made { try? fm.removeItem(at: url) } } }
        for (name, data) in changes {
            guard NoteLibrary.isAttachmentName(name) else { throw NoteEditError(.edt022) }
            if let index = updated.firstIndex(where: { $0.name.utf8.elementsEqual(name.utf8) }) {
                obsolete.append(folder.appending(path: updated.remove(at: index).file))
            }
            if let data {
                let file = String(next); next += 1
                let url = folder.appending(path: file)
                try NoteFiles.atomic(data, to: url)
                made.append(url)
                updated.append((name, file))
            }
        }
        updated.sort { $0.name.utf8.lexicographicallyPrecedes($1.name.utf8) }
        let map = updated.map { ["name": $0.name, "file": $0.file] }
        try NoteFiles.atomic(JSONSerialization.data(withJSONObject: map, options: .sortedKeys),
                             to: directory.appending(path: "attach.json"))
        published = true
        for url in obsolete { ErrorLog.attempt("edit.obsolete.remove") { try fm.removeItem(at: url) } }
    }
}
