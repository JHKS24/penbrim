import Foundation
import CoreFoundation

public struct LectureLine: Equatable, Sendable, Codable {
    public let startMs: Int64?, endMs: Int64?, text: String
    public init(startMs: Int64?, endMs: Int64?, text: String) { self.startMs = startMs; self.endMs = endMs; self.text = text }
    public init(from decoder: any Decoder) throws {
        var c = try decoder.unkeyedContainer()
        startMs = try c.decodeIfPresent(Int64.self); endMs = try c.decodeIfPresent(Int64.self); text = try c.decode(String.self)
    }
    public func encode(to encoder: any Encoder) throws {
        var c = encoder.unkeyedContainer(); try c.encode(startMs); try c.encode(endMs); try c.encode(text)
    }
}
public struct LectureTextFile: Equatable, Sendable, Codable {
    var version = 1
    public let id: String, name: String, importedAt: Int64, lines: [LectureLine]
    public init(id: String, name: String, importedAt: Int64, lines: [LectureLine]) {
        self.id = id; self.name = name; self.importedAt = importedAt; self.lines = lines
    }
}

public enum LectureText {
    public static let MAX_TEXT = 2 * 1024 * 1024
    public static let MAX_LINES = 40_000
    private static let timePattern = #"(?:(\d+):)?(\d{1,2}):(\d{2})(?:[.,](\d{1,3}))?"#
    private static func time(_ s: String) -> Int64? {
        guard let m = s.tutorMatch("^" + timePattern + "$") else { return nil }
        let ms = m[4].isEmpty ? "0" : m[4] + String(repeating: "0", count: 3 - m[4].count)
        return ((Int64(m[1]) ?? 0) * 3600 + (Int64(m[2]) ?? 0) * 60 + (Int64(m[3]) ?? 0)) * 1000 + (Int64(ms) ?? 0)
    }
    public static func parse(fileName: String, bytes: Data) -> [LectureLine] {
        let decoded: String
        if bytes.starts(with: [0xff, 0xfe]) { decoded = String(data: bytes.dropFirst(2), encoding: .utf16LittleEndian) ?? "" }
        else if bytes.starts(with: [0xfe, 0xff]) { decoded = String(data: bytes.dropFirst(2), encoding: .utf16BigEndian) ?? "" }
        else if let utf8 = String(data: bytes, encoding: .utf8) { decoded = utf8 }
        else {
            let encoding = CFStringConvertEncodingToNSStringEncoding(CFStringEncoding(CFStringEncodings.dosKorean.rawValue))
            decoded = String(data: bytes, encoding: String.Encoding(rawValue: encoding)) ?? ""
        }
        var text = decoded
        if text.hasPrefix("\u{feff}") { text.removeFirst() }
        text = text.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
        let blocks = text.replacingOccurrences(of: #"\n[\t ]*\n+"#, with: "\u{0}", options: .regularExpression).components(separatedBy: "\u{0}")
        var out: [LectureLine] = [], used = 0
        func add(_ start: Int64?, _ end: Int64?, _ body: String) -> Bool {
            let clean = body.replacingOccurrences(of: #"</?[A-Za-z][^>]*>"#, with: "", options: .regularExpression)
                .replacingOccurrences(of: #"\{\\[^}]*\}"#, with: "", options: .regularExpression).trimmingCharacters(in: .whitespacesAndNewlines)
            if clean.isEmpty { return true }
            if let last = out.last, last.text == clean {
                out[out.count - 1] = LectureLine(startMs: last.startMs, endMs: end, text: clean); return true
            }
            guard out.count < MAX_LINES, used + clean.utf8.count <= MAX_TEXT else { return false }
            out.append(.init(startMs: start, endMs: end, text: clean)); used += clean.utf8.count; return true
        }
        let timed = ["srt", "vtt"].contains((fileName as NSString).pathExtension.lowercased())
        for block in blocks {
            let lines = block.components(separatedBy: "\n")
            if timed {
                let first = (lines.first ?? "").trimmingCharacters(in: .whitespaces)
                if first == "NOTE" || first.hasPrefix("NOTE ") || first.hasPrefix("NOTE\t") { continue }
                guard let i = lines.firstIndex(where: { $0.contains("-->") }) else { continue }
                let pair = lines[i].components(separatedBy: "-->")
                guard pair.count >= 2, let start = time(pair[0].trimmingCharacters(in: .whitespaces)),
                      let end = time(pair[1].trimmingCharacters(in: .whitespaces).components(separatedBy: .whitespaces)[0]) else { continue }
                if !add(start, end, lines.dropFirst(i + 1).joined(separator: "\n")) { break }
            } else {
                var start: Int64?, body = "", full = false
                for line in lines {
                    let m = line.tutorMatch(#"^\[?((?:\d+:)?\d{1,2}:\d{2}(?:[.,]\d{1,3})?)\]?\s*"#)
                    if m != nil, !body.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        if !add(start, nil, body) { full = true; break }; body = ""
                    }
                    if let m { start = time(m[1]) }
                    let words = m.map { String(line.dropFirst($0[0].count)) } ?? line
                    body += (body.isEmpty ? "" : "\n") + words
                }
                if full || !add(start, nil, body) { break }
            }
        }
        return out
    }

    public static func passagesFor(pageText: String, files: [LectureTextFile], budget: Int = 3000) -> String {
        let query = LectureTerms.terms(pageText)
        if query.isEmpty { return "" }
        struct Window { let file: Int, center: Int, range: ClosedRange<Int>, terms: [String: Int] }
        var windows: [Window] = []
        for (f, file) in files.enumerated() {
            for i in file.lines.indices {
                let r = max(0, i - 1)...min(file.lines.count - 1, i + 1)
                windows.append(Window(file: f, center: i, range: r, terms: LectureTerms.terms(r.map { file.lines[$0].text }.joined(separator: " "))))
            }
        }
        var df: [String: Int] = [:]
        for w in windows { for t in w.terms.keys { df[t, default: 0] += 1 } }
        func weight(_ t: String, _ tf: Int) -> Double { (1 + log(Double(tf))) * log((Double(windows.count) + 1) / Double(df[t] ?? 1)) * (df[t] == nil ? 0 : 1) }
        let qn = sqrt(query.reduce(0) { $0 + pow(weight($1.key, $1.value), 2) })
        if qn == 0 { return "" }
        let ranked: [(Int, Double)] = windows.enumerated().compactMap { i, w in
            let norm = sqrt(w.terms.reduce(0) { $0 + pow(weight($1.key, $1.value), 2) })
            let dot = query.reduce(0.0) { sum, kv in sum + (w.terms[kv.key].map { weight(kv.key, kv.value) * weight(kv.key, $0) } ?? 0) }
            return norm > 0 && dot > 0 ? (i, dot / (norm * qn)) : nil
        }.sorted { $0.1 == $1.1 ? $0.0 < $1.0 : $0.1 > $1.1 }
        func stamp(_ ms: Int64) -> String {
            let s = ms / 1000
            return s >= 3600 ? String(format: "%lld:%02lld:%02lld", s / 3600, s / 60 % 60, s % 60) : String(format: "%02lld:%02lld", s / 60, s % 60)
        }
        func render(_ chosen: [Int]) -> String {
            let sorted = chosen.map { windows[$0] }.sorted {
                if $0.file != $1.file { return $0.file < $1.file }
                return (files[$0.file].lines[$0.center].startMs ?? Int64($0.center)) < (files[$1.file].lines[$1.center].startMs ?? Int64($1.center))
            }
            var parts: [String] = []
            for f in files.indices {
                let ws = sorted.filter { $0.file == f }
                if ws.isEmpty { continue }
                parts.append(files[f].name + "\n" + ws.map { w in w.range.map { i in
                    let l = files[f].lines[i]; return (l.startMs.map { "[\(stamp($0))] " } ?? "") + l.text
                }.joined(separator: "\n") }.joined(separator: "\n\n"))
            }
            return parts.joined(separator: "\n\n")
        }
        var selected: [Int] = []
        for (i, _) in ranked {
            let w = windows[i]
            if selected.contains(where: { windows[$0].file == w.file && windows[$0].range.overlaps(w.range) }) { continue }
            if render(selected + [i]).utf16.count <= budget { selected.append(i) }
        }
        return render(selected)
    }
}

public struct LectureTextStore {
    static let prefix = "penlens-lecture-text-v1-"
    let attachments: TutorAttachments
    public init(documents: URL) { attachments = TutorAttachments(documents: documents) }
    public static func filename(_ id: String) -> String { prefix + id + ".json" }
    public static func isReservedFilename(_ name: String) -> Bool { name.hasPrefix(prefix) && name.hasSuffix(".json") }
    public func add(_ noteId: String, name: String, bytes: Data) throws -> LectureTextFile {
        let file = LectureTextFile(id: UUID().uuidString, name: name, importedAt: Int64(Date().timeIntervalSince1970 * 1000), lines: LectureText.parse(fileName: name, bytes: bytes))
        try attachments.write(noteId, Self.filename(file.id), JSONEncoder().encode(file)); return file
    }
    public func list(_ noteId: String) throws -> [LectureTextFile] {
        guard let note = attachments.library.note(id: noteId) else { return [] }
        return try note.attachmentNames().filter(Self.isReservedFilename).map {
            try JSONDecoder().decode(LectureTextFile.self, from: Data(contentsOf: note.attachmentURL($0)!))
        }.sorted { $0.importedAt == $1.importedAt ? $0.id < $1.id : $0.importedAt < $1.importedAt }
    }
    public func remove(_ noteId: String, id: String) throws { try attachments.write(noteId, Self.filename(id), nil) }
}

extension String {
    func tutorMatch(_ pattern: String) -> [String]? {
        guard let regex = try? NSRegularExpression(pattern: pattern),
              let m = regex.firstMatch(in: self, range: NSRange(startIndex..., in: self)) else { return nil }
        return (0..<m.numberOfRanges).map { i in Range(m.range(at: i), in: self).map { String(self[$0]) } ?? "" }
    }
}
