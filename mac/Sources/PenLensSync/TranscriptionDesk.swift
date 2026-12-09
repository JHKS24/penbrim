import Combine
import Foundation

@MainActor
public final class TranscriptionDesk: ObservableObject {
    public struct Work: Sendable, Identifiable, Equatable {
        public let noteID: String
        public let recording: String
        public let language: String
        public let requestedAt: Int
        public let automatic: Bool
        public var id: String { "\(noteID)/\(recording)" }
    }
    @Published public var acceptRequests = true {
        didSet { if !acceptRequests { queue.removeAll { $0.automatic }; if current?.automatic == true { cancel() } }; runNext() }
    }
    @Published public private(set) var queue: [Work] = []
    @Published public private(set) var current: Work?
    @Published public private(set) var progress: Double = 0
    @Published public private(set) var lastError: String?
    @Published public private(set) var localResults: [String: FileTranscript] = [:]
    private let reader: BackupReader
    private let cacheDirectory: URL
    private let transcriber: @Sendable (URL, Locale, @escaping @Sendable (Double) -> Void) async throws -> FileTranscript
    private var task: Task<Void, Never>?
    private var refreshing = false
    private struct Cached {
        let result: TranscriptionResult
        let uploaded: Bool
        let automatic: Bool
    }

    public init(reader: BackupReader, cacheDirectory: URL,
                transcriber: @escaping @Sendable (URL, Locale, @escaping @Sendable (Double) -> Void) async throws -> FileTranscript = MacTranscriber.transcribe) {
        self.reader = reader; self.cacheDirectory = cacheDirectory; self.transcriber = transcriber
    }
    public func refresh() async {
        guard !refreshing else { return }
        refreshing = true; defer { refreshing = false }
        do {
            let requests = try await reader.transcriptionRequests()
            let cached = try readCache()
            for value in cached { localResults[workID(value.result.id, value.result.recording)] = value.result.transcript }
            queue.removeAll { work in work.automatic && !requests.contains { $0.id == work.noteID && $0.recording == work.recording && $0.at == work.requestedAt } }
            if let current, current.automatic,
               !requests.contains(where: { $0.id == current.noteID && $0.recording == current.recording && $0.at == current.requestedAt }) { cancel() }
            for value in cached where !value.uploaded && (!value.automatic || acceptRequests) {
                if value.automatic && !requests.contains(where: { $0.id == value.result.id && $0.recording == value.result.recording && $0.at <= value.result.at }) { continue }
                enqueue(Work(noteID: value.result.id, recording: value.result.recording, language: value.result.transcript.language,
                             requestedAt: requests.first { $0.id == value.result.id && $0.recording == value.result.recording }?.at ?? value.result.at,
                             automatic: value.automatic))
            }
            if acceptRequests {
                for request in requests.sorted(by: { $0.at < $1.at }) {
                    if cached.contains(where: { $0.result.id == request.id && $0.result.recording == request.recording && $0.result.at >= request.at && $0.result.transcript.language == request.language }) { continue }
                    enqueue(Work(noteID: request.id, recording: request.recording, language: request.language, requestedAt: request.at, automatic: true))
                }
            }
            runNext()
        } catch { lastError = describe(error) }
    }
    public func transcribe(note: LocalNote, recording: RecordingItem, locale: Locale = Locale(identifier: "ko-KR")) {
        guard recording.url.deletingLastPathComponent().standardizedFileURL == note.directory.appending(path: "audio").standardizedFileURL else {
            lastError = TranscriptionError.missingRecording.localizedDescription; return
        }
        let language = locale.identifier.replacingOccurrences(of: "_", with: "-")
        guard ["ko-KR", "en-US"].contains(language) else { lastError = TranscriptionError.modelMissing(language).localizedDescription; return }
        enqueue(Work(noteID: note.id, recording: recording.url.lastPathComponent, language: language,
                     requestedAt: Int(Date().timeIntervalSince1970 * 1000), automatic: false))
        runNext()
    }
    public func transcript(noteID: String, recording: RecordingItem) -> FileTranscript? { localResults[workID(noteID, recording.id)] }
    public func cancel() { task?.cancel() }
    public func stop() { queue.removeAll(); task?.cancel() }

    private func enqueue(_ work: Work) {
        guard current?.id != work.id, !queue.contains(where: { $0.id == work.id }) else { return }
        queue.append(work)
    }
    private func runNext() {
        guard task == nil, !queue.isEmpty else { return }
        let work = queue.removeFirst()
        current = work; progress = 0; lastError = nil
        task = Task { [weak self] in
            guard let self else { return }
            do { try await perform(work) }
            catch is CancellationError { }
            catch { lastError = describe(error) }
            current = nil; task = nil; runNext()
        }
    }
    private func perform(_ work: Work) async throws {
        let previous = try readCache().first { $0.result.id == work.noteID && $0.result.recording == work.recording }
        let result: TranscriptionResult
        if let previous, previous.result.at >= work.requestedAt, previous.result.transcript.language == work.language {
            if previous.uploaded { return }
            result = previous.result
        } else {
            guard var note = await reader.transcriptionNote(id: work.noteID) else { throw TranscriptionError.missingRecording }
            if note.driveOnly { note = try await reader.bringBack(id: work.noteID) { _, _ in } }
            guard let recording = note.recordingItems().first(where: { $0.id == work.recording }) else { throw TranscriptionError.missingRecording }
            try FileManager.default.createDirectory(at: cacheDirectory, withIntermediateDirectories: true)
            let audio = cacheDirectory.appending(path: ".audio-\(UUID().uuidString).m4a")
            try FileManager.default.copyItem(at: recording.url, to: audio)
            defer { try? FileManager.default.removeItem(at: audio) }
            let transcript = try await transcriber(audio, Locale(identifier: work.language)) { [weak self] value in
                Task { @MainActor [weak self] in if self?.current == work { self?.progress = min(1, max(0, value)) } }
            }
            try Task.checkCancellation()
            result = try TranscriptionResult(id: work.noteID, recording: work.recording,
                at: max(work.requestedAt, Int(Date().timeIntervalSince1970 * 1000)), transcript: transcript)
            try save(Cached(result: result, uploaded: false, automatic: work.automatic))
        }
        localResults[work.id] = result.transcript
        try Task.checkCancellation()
        if work.automatic {
            guard acceptRequests, try await reader.transcriptionRequests().contains(where: {
                $0.id == work.noteID && $0.recording == work.recording && $0.language == work.language && $0.at <= result.at
            }) else { return }
        }
        try await reader.uploadTranscript(result)
        try save(Cached(result: result, uploaded: true, automatic: work.automatic))
        progress = 1
    }
    private func workID(_ id: String, _ recording: String) -> String { "\(id)/\(recording)" }
    private func save(_ cached: Cached) throws {
        try FileManager.default.createDirectory(at: cacheDirectory, withIntermediateDirectories: true)
        let root: [String: Any] = ["result": try JSONSerialization.jsonObject(with: cached.result.encoded()),
                                   "uploaded": cached.uploaded, "automatic": cached.automatic]
        try JSONSerialization.data(withJSONObject: root, options: [.sortedKeys]).write(to: cacheDirectory.appending(path: cached.result.logicalName), options: .atomic)
    }
    private func readCache() throws -> [Cached] {
        guard FileManager.default.fileExists(atPath: cacheDirectory.path) else { return [] }
        let urls = try FileManager.default.contentsOfDirectory(at: cacheDirectory, includingPropertiesForKeys: [.fileSizeKey])
        return try urls.filter { $0.lastPathComponent.hasPrefix("penlens-transcript-v1-") && $0.pathExtension == "json" }.prefix(3000).map { url in
            guard let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize, size <= TranscriptionProtocol.maxBytes + 1024 else { throw TranscriptionError.format }
            guard let root = try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any],
                  let result = root["result"], let uploaded = root["uploaded"] as? Bool, let automatic = root["automatic"] as? Bool else { throw TranscriptionError.format }
            return Cached(result: try TranscriptionProtocol.result(JSONSerialization.data(withJSONObject: result), expectedName: url.lastPathComponent), uploaded: uploaded, automatic: automatic)
        }
    }
}
