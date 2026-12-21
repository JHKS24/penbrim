import Foundation
import CoreFoundation

public struct RecordingTranscript: Sendable, Hashable {
    public let attachment: String
    public let engine: String
    public let at: Int64
}

public struct RecordingItem: Sendable, Hashable, Identifiable {
    public let url: URL
    public let startedAt: Date
    public let number: Int
    public let title: String?
    public let transcripts: [RecordingTranscript]
    public var id: String { url.lastPathComponent }
    public var name: String { title ?? "녹음 \(number)" }
    public var label: String { label(now: Date()) }
    public func label(now: Date, timeZone: TimeZone = .current) -> String {
        var calendar = Calendar(identifier: .gregorian); calendar.timeZone = timeZone
        let format = DateFormatter(); format.locale = Locale(identifier: "ko_KR"); format.timeZone = timeZone
        format.calendar = calendar
        format.dateFormat = calendar.component(.year, from: startedAt) == calendar.component(.year, from: now)
            ? "M월 d일 a h:mm" : "yyyy년 M월 d일 a h:mm"
        return format.string(from: startedAt)
    }
    public init(url: URL, startedAt: Date, number: Int, title: String?, transcripts: [RecordingTranscript] = []) {
        self.url = url; self.startedAt = startedAt; self.number = number; self.title = title; self.transcripts = transcripts
    }
}

public enum RecordingNames {
    public static let name = "penlens-recordings-v1.json"
    public static let maxBytes = 2 * 1024 * 1024
    public struct Row: Sendable {
        public let file: String
        public let number: Int
        public let title: String?
        public let transcripts: [RecordingTranscript]
    }
    public struct Index: Sendable {
        public let next: Int
        public let recordings: [Row]
    }
    public static func parse(_ data: Data) throws -> Index {
        guard !data.isEmpty, data.count <= maxBytes,
              let root = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              exactInteger(root["version"]) == 1, let next = exactInteger(root["next"]), (1...Int(Int32.max)).contains(next),
              let rows = root["recordings"] as? [[String: Any]], rows.count <= 3000 else { throw TranscriptionError.format }
        var files = Set<String>(), numbers = Set<Int>(), links = Set<String>()
        let parsed: [Row] = try rows.map { row in
            guard let file = row["file"] as? String, TranscriptionProtocol.isRecording(file), files.insert(file).inserted,
                  let number = exactInteger(row["number"]), number > 0, number < next, numbers.insert(number).inserted,
                  let transcripts = row["transcripts"] as? [[String: Any]], transcripts.count <= 100,
                  row["title"] is NSNull || row["title"] is String else { throw TranscriptionError.format }
            let title = row["title"] as? String
            if let title, title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || title.utf16.count > 120 || hasControl(title) {
                throw TranscriptionError.format
            }
            let items = try transcripts.map { t -> RecordingTranscript in
                guard let attachment = t["file"] as? String, NoteLibrary.isAttachmentName(attachment), attachment.hasSuffix(".txt"),
                      links.insert(attachment).inserted, let engine = t["engine"] as? String, ["device", "mac", "openai"].contains(engine),
                      let at = exactInteger(t["at"]), at > 0 else { throw TranscriptionError.format }
                let source = t["provider"] as? String
                let label = engine == "openai" ? source.flatMap { ["groq", "local", "compatible"].contains($0) ? $0 : nil } : nil
                return RecordingTranscript(attachment: attachment, engine: label ?? engine, at: Int64(at))
            }
            return Row(file: file, number: number, title: title, transcripts: items)
        }
        return Index(next: next, recordings: parsed)
    }
}

extension LocalNote {
    public func recordingItems() -> [RecordingItem] {
        let index: RecordingNames.Index? = attachmentURL(RecordingNames.name).flatMap { url in
            guard let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize, size <= RecordingNames.maxBytes else { return nil }
            return (try? Data(contentsOf: url)).flatMap { try? RecordingNames.parse($0) }
        }
        var next = index?.next ?? 1
        return recordings().filter { TranscriptionProtocol.isRecording($0.lastPathComponent) && Int64($0.deletingPathExtension().lastPathComponent) != nil }
            .sorted { Int64($0.deletingPathExtension().lastPathComponent)! < Int64($1.deletingPathExtension().lastPathComponent)! }.map { url in
            let row = index?.recordings.first { $0.file == url.lastPathComponent }
            let number = row?.number ?? next
            if row == nil { next += 1 }
            let millis = Int64(url.deletingPathExtension().lastPathComponent)!
            return RecordingItem(url: url, startedAt: Date(timeIntervalSince1970: Double(millis) / 1000), number: number,
                                 title: row?.title, transcripts: row?.transcripts ?? [])
        }
    }
    public func mediaAttachmentNames() -> [String] {
        attachmentNames().filter { name in
            !(name.hasPrefix("penlens-") || name.hasPrefix("image-") && name.hasSuffix(".tmp"))
        }
    }
}

func exactInteger(_ value: Any?) -> Int? {
    guard let n = value as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID(),
          !["f", "d"].contains(String(cString: n.objCType)), let number = Int(n.stringValue) else { return nil }
    return number
}
func hasControl(_ text: String, allowWhitespace: Bool = false) -> Bool {
    text.unicodeScalars.contains { s in
        (s.value < 32 || (127...159).contains(s.value)) && !(allowWhitespace && [9, 10, 13].contains(s.value))
    }
}
