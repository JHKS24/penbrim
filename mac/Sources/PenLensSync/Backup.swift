import CryptoKit
import ImageIO
import Foundation

public struct RemoteFile: Sendable, Equatable, Codable {
    public let id: String
    public let name: String
    public let created: String
    public let size: Int64?
    public let version: String?
    public let properties: [String: String]

    public init(id: String, name: String, created: String, size: Int64?, version: String? = nil, properties: [String: String] = [:]) {
        self.id = id; self.name = name; self.created = created; self.size = size; self.version = version; self.properties = properties
    }

    public var createdTime: Date? {
        let format = ISO8601DateFormatter()
        format.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        if let date = format.date(from: created) { return date }
        format.formatOptions = [.withInternetDateTime]
        return format.date(from: created)
    }
}

public enum RemoteError: Error, Equatable, CustomStringConvertible, CodedError {
    case notFound
    case tooLarge
    case signedOut
    case http(Int, String)
    case offline(String)
    case retryAfter(String, TimeInterval)
    case blocked(String)

    public var errorCode: ErrorCode {
        switch self {
        case .notFound: .drv001
        case .tooLarge: .drv002
        case .signedOut: .drv003
        case .http: .drv004
        case .offline: .drv005
        case .retryAfter: .drv006
        case .blocked: .drv007
        }
    }
    public var errorArguments: [String] {
        switch self {
        case .notFound, .tooLarge, .signedOut: []
        case .http(let code, let message): ["\(code)", message]
        case .offline(let message), .retryAfter(let message, _), .blocked(let message): [message]
        }
    }
    public var description: String { errorText() }
}

extension RemoteError {
    var stopsPass: Bool {
        switch self { case .signedOut, .retryAfter, .blocked, .offline: true; default: false }
    }
}

public protocol RemoteSource: Sendable {
    func list() async throws -> [RemoteFile]
    func lookup(_ name: String) async throws -> RemoteFile?
    func download(_ file: RemoteFile, to: URL, limit: Int64) async throws
    func download(_ file: RemoteFile, limit: Int64) async throws -> Data
    func download(_ file: RemoteFile, limit: Int64, progress: @escaping @Sendable (Int64) -> Void) async throws -> Data
}

extension RemoteSource {
    public func lookup(_ name: String) async throws -> RemoteFile? { try await BackupReader.pick(name, in: list()) }
    public func download(_ file: RemoteFile, to: URL, limit: Int64) async throws {
        try await download(file, limit: limit).write(to: to, options: .atomic)
    }

    public func download(_ file: RemoteFile, limit: Int64, progress: @escaping @Sendable (Int64) -> Void) async throws -> Data {
        let data = try await download(file, limit: limit)
        progress(Int64(data.count))
        return data
    }
}

public struct CatalogEntry: Sendable, Equatable {
    public let id: String
    public let host: String
    public let sha: String
}

public enum BackupFormatError: Error, Equatable, CustomStringConvertible, CodedError {
    case damagedCatalog
    case unsupportedCatalog
    case tooManyEntries
    case damagedDeletions
    case damagedNote(String)
    case hashMismatch

    public var errorCode: ErrorCode {
        switch self {
        case .damagedCatalog: .bak001
        case .unsupportedCatalog: .bak002
        case .tooManyEntries: .bak003
        case .damagedDeletions: .bak004
        case .damagedNote: .bak005
        case .hashMismatch: .bak006
        }
    }
    public var errorArguments: [String] {
        if case .damagedNote(let why) = self { return [why] }
        return []
    }
    public var description: String { errorText() }

    static func damaged(_ reason: ErrorCode, _ arguments: String...) -> BackupFormatError {
        .damagedNote(ErrorText.text(reason, arguments))
    }
}

public enum Catalog {
    public static let name = "penlens-catalog-v1.json"
    public static let maxBytes: Int64 = 2 * 1024 * 1024
    static let maxEntries = 3_000

    public static func parse(_ data: Data) throws -> [CatalogEntry] {
        guard data.count <= maxBytes, let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw BackupFormatError.damagedCatalog
        }
        guard (json["version"] as? NSNumber)?.intValue == 1 else { throw BackupFormatError.unsupportedCatalog }
        guard let rows = json["entries"] as? [Any] else { throw BackupFormatError.damagedCatalog }
        guard rows.count <= maxEntries else { throw BackupFormatError.tooManyEntries }
        return try rows.map { row in
            guard let item = row as? [String: Any], let id = item["id"] as? String, let host = item["host"] as? String,
                  let sha = item["sha256"] as? String, isNoteId(id), isDevice(host), sha.isLowerHex(count: 64)
            else { throw BackupFormatError.damagedCatalog }
            return CatalogEntry(id: id, host: host, sha: sha)
        }
    }

    public static func latest(_ entries: [CatalogEntry]) -> [String: String] {
        var newest: [String: String] = [:]
        for entry in entries { newest[entry.id] = entry.sha }
        return newest
    }

    public static func snapshotName(_ sha: String) -> String { "penlens-v1-\(sha).zip" }

    static func isNoteId(_ id: String) -> Bool {
        (1...80).contains(id.utf8.count) && id.utf8.allSatisfy { c in
            (48...57).contains(c) || (65...90).contains(c) || (97...122).contains(c) || c == 45 || c == 95
        }
    }

    static func isDevice(_ host: String) -> Bool {
        host.utf8.count == 36 && host.utf8.allSatisfy { c in (48...57).contains(c) || (97...102).contains(c) || c == 45 }
    }
}

public enum Deletions {
    public static let name = "penlens-deletions-v1.json"
    static let maxRows = 5_000

    public static func parse(_ data: Data) throws -> [String: String] {
        guard data.count <= Catalog.maxBytes, let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let version = json["version"] as? NSNumber else {
            throw BackupFormatError.damagedDeletions
        }
        guard version.intValue == 1 else { return [:] }
        guard let rows = json["deleted"] as? [Any] else { throw BackupFormatError.damagedDeletions }
        var erased: [String: String] = [:]
        for row in rows.prefix(maxRows) {
            guard let item = row as? [String: Any], let id = item["id"] as? String, Catalog.isNoteId(id) else {
                throw BackupFormatError.damagedDeletions
            }
            erased[id] = item["sha256"] as? String ?? ""
        }
        return erased
    }

    public static func visible(_ newest: [String: String], erased: [String: String]) -> [String: String] {
        newest.filter { id, sha in
            guard let gone = erased[id] else { return true }
            return !(gone.isEmpty || gone == sha)
        }
    }
}

public protocol KeyStore: Sendable {
    func driveKey() -> DriveKey?
    func save(_ key: DriveKey) throws
    func forgetKey()
}

public enum BackupState: Sendable, Equatable {
    case empty
    case plain
    case sealed
    case locked
    case encryptionRemoved
}

public struct SyncReport: Sendable, Equatable {
    public var state: BackupState = .empty
    public var added = 0
    public var updated = 0
    public var removed = 0
    public var unchanged = 0
    public var left = 0
    public var failed: [String: String] = [:]
}

public actor BackupReader {
    public typealias Progress = @Sendable (_ done: Int, _ total: Int) -> Void

    let source: RemoteSource
    let library: NoteLibrary
    let keys: KeyStore

    public init(source: RemoteSource, library: NoteLibrary, keys: KeyStore) {
        self.source = source; self.library = library; self.keys = keys
    }

    private var oversized: [String: Int64] = [:]
    func markOversized(_ id: String, generation: Int64) { oversized[id] = generation }
    func isOversized(_ id: String, generation: Int64) -> Bool { oversized[id] == generation }

    public func unlock(passphrase: String) async throws {
        try await ReaderGate.run(scope: library.root.path, background: false) { try await self.unlockPass(passphrase: passphrase) }
    }
    private func unlockPass(passphrase: String) async throws {
        let files = try await source.list()
        guard let file = Self.pick(Keyring.name, in: files) else { throw SealError.damagedKeyring }
        let ring = try Keyring(json: try await source.download(file, limit: Int64(Keyring.maxBytes)))
        let key = try await Task.detached(priority: .userInitiated) { try ring.unlock(passphrase: passphrase) }.value
        try keys.save(key)
    }

    private var lastInventory: [String: RemoteFile]?
    private var reconciledAt = Date.distantPast

    public func poll(force: Bool = false, progress: Progress? = nil, leave policy: LeavePolicy? = nil) async throws -> SyncReport? {
        if UnsavedInput.takePostponed(in: library.root) || force { lastInventory = nil }
        let files = try await source.list()
        let date = Date()
        if let lastInventory, files.count == lastInventory.count, date.timeIntervalSince(reconciledAt) < 3600,
           files.allSatisfy({ lastInventory[$0.id] == $0 }),
           policy.map({ Self.idle(library.notes(), policy: $0).isEmpty }) ?? true { return nil }
        lastInventory = nil
        let report = try await refresh(progress: progress, leave: policy, files: files)
        if report.failed.isEmpty && files.allSatisfy({ $0.version != nil }) {
            lastInventory = Dictionary(files.map { ($0.id, $0) }, uniquingKeysWith: { _, last in last })
            reconciledAt = date
        }
        return report
    }

    public func refresh(progress: Progress? = nil, leave policy: LeavePolicy? = nil) async throws -> SyncReport {
        try await refresh(progress: progress, leave: policy, files: nil)
    }

    private func refresh(progress: Progress?, leave policy: LeavePolicy?, files: [RemoteFile]?) async throws -> SyncReport {
        let before = Dictionary(library.notes().map { ($0.id, $0.sha) }, uniquingKeysWith: { a,_ in a })
        var report = try await ReaderGate.run(scope: library.root.path, background: true) {
            try await self.refreshPass(progress: progress, leave: policy, files: files)
        }
        let after = Dictionary(library.notes().map { ($0.id, $0.sha) }, uniquingKeysWith: { a,_ in a })
        report.added = after.keys.filter { before[$0] == nil }.count
        report.updated = after.keys.filter { before[$0] != nil && before[$0] != after[$0] }.count
        report.removed = before.keys.filter { after[$0] == nil }.count
        return report
    }
    private func refreshPass(progress: Progress?, leave policy: LeavePolicy?, files: [RemoteFile]?) async throws -> SyncReport {
        var report = try await receive(progress: progress, files: files)
        if let policy, report.state == .plain || report.state == .sealed {
            report.left = (try? await leaveIdle(policy)) ?? 0
        }
        return report
    }

    private func receive(progress: Progress?, files: [RemoteFile]?) async throws -> SyncReport {
        var report = try await pass(progress: progress, files: files)
        if report.failed.values.contains(RemoteError.notFound.description) {
            var again = try await pass(progress: progress)
            again.unchanged -= report.added + report.updated
            report.failed = again.failed
            report.state = again.state
            report.added += again.added; report.updated += again.updated; report.removed += again.removed
            report.unchanged = max(0, again.unchanged)
        }
        return report
    }

    struct Folder {
        let files: [RemoteFile]
        let sealed: SealedBackup?
        let state: BackupState
        var delta: DeltaFormat.Format? = nil
        var newest: [String: String] = [:]
        var erased: [String: String] = [:]
        var shown: [String: String] { Deletions.visible(newest, erased: erased) }
        func remote(_ logical: String) -> String { sealed?.remoteName(logical) ?? logical }
        func file(_ logical: String) -> RemoteFile? { BackupReader.pick(remote(logical), in: files) }
    }

    func open(readCatalog: Bool = true, listed: [RemoteFile]? = nil) async throws -> Folder {
        let files: [RemoteFile]
        if let listed { files = listed } else { files = try await source.list() }
        let stored = keys.driveKey()
        if let ringFile = Self.pick(Keyring.name, in: files) {
            let cacheFolder = Folder(files: files, sealed: nil, state: .plain)
            let cache = try deltaCache(cacheFolder).appending(path: "keyring-" + DeltaFormat.hash(Data("\(ringFile.id):\(ringFile.version ?? ringFile.created):\(ringFile.size ?? 0)".utf8)))
            let bytes: Data
            if ringFile.version != nil, let data = try? Data(contentsOf: cache) { bytes = data }
            else { bytes = try await source.download(ringFile, limit: Int64(Keyring.maxBytes)); if ringFile.version != nil { try bytes.write(to: cache, options: .atomic) } }
            let ring = try Keyring(json: bytes)
            guard let key = stored, key.id == ring.id else { return Folder(files: files, sealed: nil, state: .locked) }
            let folder = Folder(files: files, sealed: SealedBackup(key), state: .sealed)
            return readCatalog ? try await catalog(folder) : folder
        }
        if stored != nil { return Folder(files: files, sealed: nil, state: .encryptionRemoved) }
        let folder = Folder(files: files, sealed: nil, state: .plain)
        return readCatalog ? try await catalog(folder) : folder
    }

    private func catalog(_ folder: Folder) async throws -> Folder {
        if let (data, _) = try await read(DeltaFormat.formatName, in: folder, limit: 65536) {
            var updated = folder; updated.delta = try DeltaFormat.format(data); return updated
        }
        guard let (data, _) = try await read(Catalog.name, in: folder, limit: Catalog.maxBytes) else {
            return Folder(files: folder.files, sealed: folder.sealed, state: .empty)
        }
        if let sentinel = try? DeltaJSON.parse(data, limit: Catalog.maxBytes),
           (try? sentinel["version"].integer) == 2, (try? sentinel["minReader"].integer) == 2,
           (try? sentinel["format"].text) == DeltaFormat.formatName {
            throw RemoteError.retryAfter(ErrorCode.drv033.korean, 1)
        }
        var read = folder
        read.newest = Catalog.latest(try Catalog.parse(data))
        read.erased = try await self.read(Deletions.name, in: folder, limit: Catalog.maxBytes).map { try Deletions.parse($0.0) } ?? [:]
        return read
    }

    static let controlNames = [Catalog.name, Deletions.name, TrashCatalog.name, DeltaFormat.formatName, "penlens-gc-v2.json", TranscriptionProtocol.requestsName]
    static func controlCacheName(_ file: RemoteFile) -> String {
        "control-" + DeltaFormat.hash(Data("\(file.id)\n\(file.version ?? file.created)\n\(file.size ?? 0)\n\(file.name)".utf8))
    }
    func trimControls(_ folder: Folder, cache: URL) throws {
        let keep = Set(Self.controlNames.compactMap { folder.file($0) }.filter { $0.version != nil }.map(Self.controlCacheName))
        for file in try FileManager.default.contentsOfDirectory(at: cache, includingPropertiesForKeys: nil)
            where file.lastPathComponent.hasPrefix("control-") && !keep.contains(file.lastPathComponent) {
            try FileManager.default.removeItem(at: file)
        }
    }
    func trimWriterAfterOffload() async throws {
        guard let destination = source as? any RemoteDestination else { return }
        let store = try await WriterStore(library: library, scope: destination.writerScope())
        try store.trim(library: library)
    }

    func read(_ logical: String, in folder: Folder, limit: Int64,
                      progress: (@Sendable (Int64) -> Void)? = nil) async throws -> (Data, RemoteFile)? {
        guard let file = folder.file(logical) else { return nil }
        let controls = Self.controlNames
        let cache = try deltaCache(folder)
        try trimControls(folder, cache: cache)
        let cached = cache.appending(path: Self.controlCacheName(file))
        if file.version != nil, controls.contains(logical), progress == nil, let value = try? Data(contentsOf: cached), value.count <= limit { return (value, file) }
        let size = folder.sealed == nil ? limit : SealedBackup.sealedSize(plain: limit)
        let raw = if let progress { try await source.download(file, limit: size, progress: progress) }
            else { try await source.download(file, limit: size) }
        let plain = try folder.sealed?.open(raw, remote: file.name, limit: limit) ?? raw
        if file.version != nil, controls.contains(logical), progress == nil { try plain.write(to: cached, options: .atomic) }
        return (plain, file)
    }

    private func pass(progress: Progress?, files: [RemoteFile]? = nil) async throws -> SyncReport {
        var report = SyncReport()
        let folder = try await open(listed: files)
        report.state = folder.state
        guard folder.state == .plain || folder.state == .sealed else { return report }
        if folder.delta != nil {
            let result = try await deltaPass(folder, progress: progress)
            try await applyTrash(folder)
            return result
        }
        func read(_ logical: String, limit: Int64) async throws -> (Data, RemoteFile)? {
            try await self.read(logical, in: folder, limit: limit)
        }
        let shown = folder.shown

        let have = Dictionary(library.allNotes().map { ($0.id, $0.sha) }, uniquingKeysWith: { a, _ in a })
        let wanted = shown.filter { have[$0.key] != $0.value }.sorted { $0.key < $1.key }
        report.unchanged = shown.count - wanted.count
        progress?(0, wanted.count)
        for (index, (id, sha)) in wanted.enumerated() {
            try await ReaderGate.checkpoint()
            do {
                if try library.protectEdits(id: id, remote: sha) {
                    report.unchanged += 1
                    progress?(index + 1, wanted.count)
                    continue
                }
                guard let (zip, file) = try await read(Catalog.snapshotName(sha), limit: NoteLibrary.maxSnapshot) else {
                    throw RemoteError.notFound
                }
                guard Self.sha256(zip) == sha else { throw BackupFormatError.hashMismatch }
                try library.install(id: id, sha: sha, zip: zip, uploaded: file.createdTime)
                try await importInstalledConversation(id)
                if library.note(id: id)?.sha != sha { report.unchanged += 1 }
                else if have[id] == nil { report.added += 1 } else { report.updated += 1 }
            } catch is ReaderGate.Yield { throw ReaderGate.Yield() } catch {
                if let remote = error as? RemoteError, remote.stopsPass { throw error }
                if error is CancellationError { throw error }
                report.failed[id] = describe(error)
            }
            progress?(index + 1, wanted.count)
        }
        for id in have.keys where shown[id] == nil {
            do {
                if try library.receiveDeletion(id: id) { report.removed += 1 }
            } catch { report.failed[id] = describe(error) }
        }
        for (id, sha) in shown where have[id] == sha {
            do { _ = try library.protectEdits(id: id, remote: sha) }
            catch { report.failed[id] = describe(error) }
        }
        try await applyTrash(folder)
        return report
    }

    public struct LeavePolicy: Sendable {
        public var months: Int?
        public var keep: Set<String>
        public var marks: DriveOnlyMarks
        public var held: Set<String>
        public var now: Date
        public init(months: Int?, keep: Set<String>, marks: DriveOnlyMarks = DriveOnlyMarks(), held: Set<String> = [],
                    now: Date = Date()) {
            self.months = months; self.keep = keep; self.marks = marks; self.held = held; self.now = now
        }
    }

    public static let periods = [1, 3, 6]
    public static let defaultMonths = 6

    public static func idle(_ notes: [LocalNote], policy: LeavePolicy) -> [LocalNote] {
        let cutoff = policy.months.map { policy.now.addingTimeInterval(-Double($0) * 30 * 24 * 60 * 60) }
        return notes.filter { note in
            guard !note.driveOnly, !note.edited else { return false }
            if let cutoff, !policy.keep.contains(note.id), note.lastUsed <= cutoff { return true }
            return policy.marks.covers(note) && !policy.held.contains(note.id) && (note.opened ?? .distantPast) <= policy.now
        }
        .sorted { $0.lastUsed < $1.lastUsed }
    }

    func leaveIdle(_ policy: LeavePolicy) async throws -> Int {
        let folder = try await open()
        guard folder.state == .plain || folder.state == .sealed else { return 0 }
        if folder.delta != nil { return try await deltaLeave(folder, policy: policy) }
        let shown = folder.shown
        var left = 0
        for note in Self.idle(library.notes(), policy: policy) {
            guard shown[note.id] == note.sha, let file = folder.file(Catalog.snapshotName(note.sha)),
                  let stored = file.size, stored > 0 else { continue }
            if let size = note.size, stored != (folder.sealed == nil ? size : SealedBackup.sealedSize(plain: size)) { continue }
            guard let cover = Self.cover(note) else { continue }
            guard let fresh = library.note(id: note.id), fresh.sha == note.sha,
                  !Self.idle([fresh], policy: policy).isEmpty else { continue }
            do { try library.leave(id: note.id, cover: cover); left += 1 } catch { continue }
        }
        if left > 0 { try await trimWriterAfterOffload() }
        return left
    }

    public static func cover(_ note: LocalNote) -> Data? {
        let content = NoteContent(note: note)
        guard let slot = content.order.first else { return nil }
        let width = min(960, max(480, Int(680 * content.aspect(slot: slot))))
        guard let image = content.image(slot: slot, width: width) else { return nil }
        let data = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(data, "public.png" as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(destination, image, nil)
        return CGImageDestinationFinalize(destination) ? data as Data : nil
    }

    public func bringBack(id: String, progress: @escaping @Sendable (Int64, Int64) -> Void) async throws -> LocalNote {
        try await ReaderGate.run(scope: library.root.path, background: false) {
            try await self.bringBackPass(id: id, progress: progress)
        }
    }
    private func bringBackPass(id: String, progress: @escaping @Sendable (Int64, Int64) -> Void) async throws -> LocalNote {
        guard let note = library.note(id: id) else { throw DriveOnlyError.missing }
        guard note.driveOnly else { return note }
        let folder = try await open()
        switch folder.state {
        case .plain, .sealed: break
        case .locked: throw DriveOnlyError.locked
        case .encryptionRemoved: throw DriveOnlyError.encryptionRemoved
        case .empty: throw DriveOnlyError.missing
        }
        if folder.delta != nil {
            let report = try await deltaPass(folder, progress: nil, force: [id])
            if let failure = report.failed[id] { throw BackupFormatError.damagedNote(failure) }
            guard let back = library.note(id: id), !back.driveOnly else { throw DriveOnlyError.missing }
            progress(back.size ?? 0, back.size ?? 0)
            return back
        }
        let sha: String
        if let shown = folder.shown[id] { sha = shown }
        else if let gone = folder.erased[id], folder.newest[id] == nil || gone.isEmpty || gone == folder.newest[id] {
            _ = try library.receiveDeletion(id: id)
            throw DriveOnlyError.erased
        } else { sha = note.sha }
        guard let file = folder.file(Catalog.snapshotName(sha)) else { throw DriveOnlyError.missing }
        let total = file.size ?? 0
        guard let (zip, _) = try await read(Catalog.snapshotName(sha), in: folder, limit: NoteLibrary.maxSnapshot,
                                            progress: { progress($0, total) }) else { throw DriveOnlyError.missing }
        guard Self.sha256(zip) == sha else { throw BackupFormatError.hashMismatch }
        try library.install(id: id, sha: sha, zip: zip, uploaded: file.createdTime)
        try await importInstalledConversation(id)
        guard let back = library.note(id: id) else { throw DriveOnlyError.missing }
        return back
    }

    public func bringAllBack(staying marks: DriveOnlyMarks = DriveOnlyMarks(),
                             step: @escaping @Sendable (Int, Int) -> Void) async -> (Int, Int) {
        let away = library.notes().filter { $0.driveOnly && !marks.covers($0) }
        var brought = 0, missed = 0
        for (index, note) in away.enumerated() {
            step(index, away.count)
            if (try? await bringBack(id: note.id) { _, _ in }) != nil { brought += 1 } else { missed += 1 }
        }
        return (brought, missed)
    }

    static func pick(_ name: String, in files: [RemoteFile]) -> RemoteFile? {
        files.filter { $0.name == name }.min { a, b in
            a.created != b.created ? a.created.utf16.lexicographicallyPrecedes(b.created.utf16)
                : a.id.utf16.lexicographicallyPrecedes(b.id.utf16)
        }
    }

    static func sha256(_ data: Data) -> String { SHA256.hash(data: data).hex }

    public static func pickForChecks(_ name: String, _ files: [RemoteFile]) -> RemoteFile? { pick(name, in: files) }
}

public func describe(_ error: Error) -> String {
    switch error {
    case let e as RemoteError: e.description
    case let e as BackupFormatError: e.description
    case let e as ZipError: e.description
    case let e as SealError: e.description
    case let e as KeychainError: e.description
    case let e as DriveOnlyError: e.description
    default: error.localizedDescription
    }
}

public enum DriveOnlyError: Error, Equatable, CustomStringConvertible, CodedError {
    case missing
    case erased
    case locked
    case encryptionRemoved

    public var errorCode: ErrorCode {
        switch self {
        case .missing: .drv020
        case .erased: .drv021
        case .locked: .drv022
        case .encryptionRemoved: .drv023
        }
    }
    public var description: String { errorText() }
}
