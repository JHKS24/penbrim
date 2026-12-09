import CryptoKit
import Foundation

public enum TranscriptionError: Error, LocalizedError, Sendable {
    case format, unavailable, modelMissing(String), noSpeech, readOnly, resultWaiting, missingRecording
    public var errorDescription: String? {
        switch self {
        case .format: "녹음 전사 파일 형식이 올바르지 않아요."
        case .unavailable: "Mac 전사는 macOS 26 이상과 SpeechTranscriber를 지원하는 Mac이 필요해요."
        case .modelMissing(let language): "이 Mac에 \(language == "ko-KR" ? "한국어" : "영어") 음성 모델이 없어요. 시스템에서 모델을 준비한 뒤 다시 시도해 주세요."
        case .noSpeech: "녹음에서 알아들을 수 있는 말을 찾지 못했어요."
        case .readOnly: "이 연결에는 전사 결과를 올릴 수 없어요. Google Drive를 연결해 주세요."
        case .resultWaiting: "태블릿이 이전 전사 결과를 받기를 기다리고 있어요. 태블릿에서 동기화한 뒤 다시 시도해 주세요."
        case .missingRecording: "녹음 파일이 없어요. 노트를 이 Mac으로 받은 뒤 다시 시도해 주세요."
        }
    }
}

public struct FileTranscript: Sendable {
    public let language: String
    public let segments: [(start: Int, end: Int, text: String)]
    public init(language: String, segments: [(start: Int, end: Int, text: String)]) { self.language = language; self.segments = segments }
    public func text() -> String {
        segments.map { "[\(Self.timestamp($0.start))] \($0.text.trimmingCharacters(in: .whitespacesAndNewlines))" }.joined(separator: "\n\n")
    }
    public static func timestamp(_ millis: Int) -> String {
        let seconds = max(0, millis) / 1000
        return seconds < 3600 ? String(format: "%02d:%02d", seconds / 60, seconds % 60)
            : String(format: "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    }
}

public struct TranscriptionRequest: Sendable, Hashable, Identifiable {
    public let id: String
    public let recording: String
    public let language: String
    public let at: Int
    public let host: String
    public var queueID: String { "\(id)/\(recording)/\(host)/\(at)" }
}

public struct TranscriptionResult: Sendable {
    public let id: String
    public let recording: String
    public let at: Int
    public let transcript: FileTranscript
    public var logicalName: String { TranscriptionProtocol.resultName(id: id, recording: recording) }
    public init(id: String, recording: String, at: Int, transcript: FileTranscript) throws {
        self.id = id; self.recording = recording; self.at = at; self.transcript = transcript
        _ = try encoded()
    }
    public func encoded() throws -> Data {
        let segments: [[Any]] = transcript.segments.map { [$0.start, $0.end, $0.text] }
        let data = try JSONSerialization.data(withJSONObject: ["version": 1, "id": id, "recording": recording,
            "language": transcript.language, "engine": "apple-speech", "at": at, "segments": segments], options: [.sortedKeys])
        try TranscriptionProtocol.validateResult(data)
        return data
    }
    init(validatedID: String, recording: String, at: Int, transcript: FileTranscript) {
        id = validatedID; self.recording = recording; self.at = at; self.transcript = transcript
    }
}

public enum TranscriptionProtocol {
    public static let requestsName = "penlens-transcribe-requests-v1.json"
    public static let maxBytes: Int64 = 2 * 1024 * 1024
    public static let maxMillis = 7 * 24 * 60 * 60 * 1000
    public static func resultName(id: String, recording: String) -> String {
        "penlens-transcript-v1-\(SHA256.hash(data: Data(id.utf8)).hex)-\(recording.dropLast(4)).json"
    }
    static func isRecording(_ name: String) -> Bool {
        NoteLibrary.isRecording(name) && Int64(name.dropLast(4)).map { $0 > 0 } == true
    }
    static func root(_ data: Data) throws -> [String: Any] {
        guard !data.isEmpty, data.count <= maxBytes,
              let root = try JSONSerialization.jsonObject(with: data) as? [String: Any], exactInteger(root["version"]) == 1 else { throw TranscriptionError.format }
        return root
    }
    static func common(_ row: [String: Any]) throws -> (String, String, String, Int) {
        guard let id = row["id"] as? String, Catalog.isNoteId(id), let recording = row["recording"] as? String, isRecording(recording),
              let language = row["language"] as? String, ["ko-KR", "en-US"].contains(language),
              let at = exactInteger(row["at"]), at > 0 else { throw TranscriptionError.format }
        return (id, recording, language, at)
    }
    public static func requests(_ data: Data) throws -> [TranscriptionRequest] {
        let root = try root(data)
        guard let rows = root["entries"] as? [[String: Any]], rows.count <= 3000 else { throw TranscriptionError.format }
        var unique = Set<String>()
        return try rows.map { row in
            let (id, recording, language, at) = try common(row)
            guard let host = row["host"] as? String, Catalog.isDevice(host), unique.insert("\(id)/\(recording)/\(host)").inserted else { throw TranscriptionError.format }
            return TranscriptionRequest(id: id, recording: recording, language: language, at: at, host: host)
        }
    }
    static func validateResult(_ data: Data) throws { _ = try result(data) }
    public static func result(_ data: Data, expectedName: String? = nil) throws -> TranscriptionResult {
        let root = try root(data)
        let (id, recording, language, at) = try common(root)
        guard root["engine"] as? String == "apple-speech", let rows = root["segments"] as? [[Any]], (1...20000).contains(rows.count),
              expectedName == nil || expectedName == resultName(id: id, recording: recording) else { throw TranscriptionError.format }
        var previous = 0, textCount = 0
        let segments = try rows.map { row -> (start: Int, end: Int, text: String) in
            guard row.count == 3, let start = exactInteger(row[0]), let end = exactInteger(row[1]), let text = row[2] as? String,
                  start >= previous, start <= maxMillis, end >= start, end <= maxMillis,
                  !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, text.utf16.count <= 16000,
                  !hasControl(text, allowWhitespace: true) else { throw TranscriptionError.format }
            previous = start; textCount += text.utf16.count
            guard textCount <= 1_000_000 else { throw TranscriptionError.format }
            return (start, end, text)
        }
        return TranscriptionResult(validatedID: id, recording: recording, at: at, transcript: FileTranscript(language: language, segments: segments))
    }
}
