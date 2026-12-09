import Foundation

public enum SyncTrigger: String { case idle, leave, quit, screenOff, manual }

public struct MacSyncSettings: Codable, Equatable {
    public init() {}
    public var automatic = true
    public var afterIdle = true
    public var idleSeconds = 30
    public var onLeave = false
    public var onQuit = false
    public var onScreenOff = false
    public var allowMetered = false

    public var idleDelay: TimeInterval? { automatic && afterIdle ? TimeInterval(idleSeconds) : nil }
    public func triggerForPoll(pending: SyncTrigger?) -> SyncTrigger? {
        if let pending, allows(pending) { return pending }
        return allows(.idle) ? .idle : nil
    }
    public func allowsNetwork(online: Bool, metered: Bool) -> Bool {
        online && (!metered || allowMetered)
    }
    public func allows(_ trigger: SyncTrigger) -> Bool {
        switch trigger {
        case .idle: return automatic && afterIdle
        case .leave: return automatic && onLeave
        case .quit: return automatic && onQuit
        case .screenOff: return automatic && onScreenOff
        case .manual: return true
        }
    }
}

@MainActor public final class NoteSync {
    private let reader: BackupReader
    private let library: NoteLibrary
    private let onError: @MainActor @Sendable (String) -> Void
    private let onPublished: @MainActor @Sendable (Set<String>) -> Void
    private var observer: NSObjectProtocol?
    private var wake: Task<Void, Never>?
    private var running: Task<Void, Error>?
    private var dirty: [String: Timing] = [:]
    private var idleDelay: TimeInterval?
    private var paused = false
    private var retryAfter = Date.distantPast
    private var failures = 0
    private var stopped = false
    private var pollPending = false
    private var reviewPending = false
    private var lastReview = Date.distantPast
    static let quietFailures = 6
    struct Timing {
        var last: Date
        func eligible(after delay: TimeInterval) -> Date { last.addingTimeInterval(delay) }
    }
    public init(source: any RemoteDestination, library: NoteLibrary, keys: any KeyStore, idleDelay: TimeInterval? = 30,
                onPublished: @escaping @MainActor @Sendable (Set<String>) -> Void = { _ in },
                onError: @escaping @MainActor @Sendable (String) -> Void = { _ in }) {
        self.library = library; self.reader = BackupReader(source: source, library: library, keys: keys)
        self.onError = onError; self.onPublished = onPublished; self.idleDelay = idleDelay
        observer = NotificationCenter.default.addObserver(forName: NoteLibrary.didEdit, object: nil, queue: nil) { [weak self] notification in
            guard let root = notification.userInfo?["root"] as? String, let id = notification.userInfo?["id"] as? String else { return }
            Task { @MainActor [weak self] in guard let self, self.library.root.path == root else { return }; self.changed(id) }
        }
        for note in library.allNotes() where note.edited { dirty[note.id] = Timing(last: Date()) }
        for id in (try? library.management().deleted.keys.map { $0 }) ?? [] { dirty[id] = Timing(last: Date()) }
        if idleDelay != nil { poll() }
    }
    public func stop() {
        stopped = true; wake?.cancel(); running?.cancel()
        if let observer { NotificationCenter.default.removeObserver(observer) }; observer = nil
    }
    public func setIdleDelay(_ delay: TimeInterval?) {
        guard idleDelay != delay else { return }
        idleDelay = delay
        if delay == nil { pollPending = false; reviewPending = false }
        schedule()
    }

    public func flushNow() async throws {
        while let running { _ = try? await running.value }
        guard !stopped, !paused else { return }
        wake?.cancel()
        begin(all: true)
        try await running?.value
    }

    public func setPaused(_ value: Bool) {
        guard paused != value else { return }
        paused = value
        if value { wake?.cancel(); wake = nil }
        else { schedule() }
    }

    public func poll(reviewLibrary: Bool = true) {
        guard !stopped, idleDelay != nil else { return }
        reviewPending = reviewPending || reviewLibrary
        pollPending = true
        schedule()
    }
    public func retry() { retryAfter = .distantPast; failures = 0; poll() }
    private func changed(_ id: String) {
        guard !stopped else { return }
        dirty[id] = Timing(last: Date())
        schedule()
    }
    private func schedule() {
        guard !stopped, !paused, running == nil else { return }
        wake?.cancel()
        guard let idleDelay else { return }
        let due = max(retryAfter, pollPending ? Date() : dirty.values.map { $0.eligible(after: idleDelay) }.min() ?? .distantFuture)
        guard due != .distantFuture else { return }
        wake = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(max(0, due.timeIntervalSinceNow))) } catch { return }
            self?.begin()
        }
    }
    private func begin(all: Bool = false) {
        guard !stopped, !paused, running == nil, all || idleDelay != nil else { return }
        let now = Date()
        let ready: Set<String>
        if let idleDelay, !all { ready = Set(dirty.filter { $0.value.eligible(after: idleDelay) <= now }.keys) }
        else { ready = Set(dirty.keys) }
        let reviewLibrary = all || reviewPending || now.timeIntervalSince(lastReview) >= 3600
        reviewPending = false
        pollPending = false
        running = Task { [weak self, reader] in
            defer { self?.running = nil; self?.schedule() }
            do {
                try await reader.publishEdits(ids: all ? nil : ready, reviewLibrary: reviewLibrary, onPublished: { [weak self] ids in
                    guard let self, !self.stopped else { return }
                    self.onPublished(ids)
                    if reviewLibrary { self.reviewPending = true }
                })
                guard let self, !self.stopped else { return }
                if reviewLibrary { self.lastReview = now }
                self.failures = 0; self.retryAfter = .distantPast
                let deleted = (try? self.library.management().deleted) ?? [:]
                for id in ready where self.library.note(id: id)?.edited != true && deleted[id] == nil { self.dirty[id] = nil }
            } catch is CancellationError { throw CancellationError() }
            catch {
                guard let self, !self.stopped else { return }
                self.reviewPending = self.reviewPending || reviewLibrary
                self.failures += 1
                var delay = min(pow(2, Double(min(6, self.failures - 1))) + Double.random(in: 0...1), 64)
                if case RemoteError.retryAfter(_, let seconds) = error { delay = max(delay, seconds) }
                self.retryAfter = Date().addingTimeInterval(delay)
                var needsYou = (error as? DriveOnlyError) == .locked || (error as? DriveOnlyError) == .encryptionRemoved ||
                    (error as? BackupFormatError) == .unsupportedCatalog || (error as? RemoteError) == .signedOut
                if case RemoteError.blocked = error { needsYou = true }
                self.pollPending = true
                if needsYou {
                    self.retryAfter = .distantFuture; self.onError(describe(error))
                } else if let oversized = error as? LegacyOversized {
                    self.failures = 0; self.onError(oversized.description)
                } else if !(error is SyncContention) && self.failures == Self.quietFailures {
                    self.onError("맥에서 고친 내용을 아직 올리지 못했어요. 연결되면 저절로 올려요. (\(describe(error)))")
                }
                throw error
            }
        }
    }
}
