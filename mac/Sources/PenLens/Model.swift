import AppKit
import CryptoKit
import Network
import Observation
import PenLensSync

extension Notification.Name {
    static let flushPenLensTyping = Notification.Name("PenLensFlushTyping")
}

@MainActor @Observable
final class AppModel {
    enum Link: Equatable {
        case needsClient
        case signedOut
        case connecting
        case connected(String)
    }

    var link: Link = .needsClient
    var backup: BackupState = .empty
    var notes: [LocalNote] = []
    var syncing = false
    var progress: (done: Int, total: Int)?
    var lastSync: Date?
    var lastReport: SyncReport?
    var message: String?
    var toast: String?
    let updater = AppUpdater()

    private(set) var driveOnly = false
    private(set) var driveOnlyMonths = BackupReader.defaultMonths
    private(set) var driveMarks = DriveOnlyMarks()
    var openNotes: [UUID: String] = [:]
    var freshNotes: [String: FreshNote] = [:]
    private(set) var bringing = false
    private(set) var online = false
    private var metered = false
    var syncSettings = MacSyncSettings() {
        didSet {
            if testFolder == nil, let data = try? JSONEncoder().encode(syncSettings) {
                UserDefaults.standard.set(data, forKey: "syncSettings")
            }
            noteSync?.setIdleDelay(syncSettings.idleDelay)
            if let pendingTrigger, !syncSettings.allows(pendingTrigger) { remember(nil) }
            applySyncNetwork(wasWaiting: !oldValue.allowsNetwork(online: online, metered: metered))
        }
    }
    private var pendingTrigger: SyncTrigger?
    private var activeSync: Task<Void, Never>?
    var syncWaitReason: String? {
        guard testFolder == nil, !syncSettings.allowsNetwork(online: online, metered: metered) else { return nil }
        return online ? uiText("sync.sync_waiting_for_an_unmetered_connection") : uiText("sync.sync_waiting_for_an_internet_connection")
    }
    private let path = NWPathMonitor()

    let keychain: Keychain
    let library: NoteLibrary
    private var noteSync: NoteSync?
    private var receiveReader: BackupReader?
    private var checking = false
    private var localChanges = true
    let testFolder = TestMode.current.folder
    private var auth: DriveAuth?
    private var pending: PendingSignIn?
    private(set) var desk: TranscriptionDesk?
    private var deskAccount: String?
    private var timer: Timer?
    private var lastPoll = Date.distantPast
    private var pollAfter = Date.distantPast
    private var pollFailures = 0

    var client: OAuthClient? { Self.builtInClient ?? keychain.client() }
    var clientIsBuiltIn: Bool { Self.builtInClient != nil }

    static let builtInClient: OAuthClient? = Bundle.main.url(forResource: "oauth-client", withExtension: "json")
        .flatMap { try? Data(contentsOf: $0) }.flatMap { try? OAuthClient(file: $0) }

    init() {
        if let testFolder {
            let root = UserDefaults.standard.string(forKey: "PenLensLibrary").map { URL(fileURLWithPath: $0) }
                ?? FileManager.default.temporaryDirectory.appending(path: "PenLens-folder-test")
            library = NoteLibrary(root: root)
            keychain = Keychain(service: TestMode.sandboxService)
            link = .connected(uiText("sync.folder", "\(testFolder.lastPathComponent)"))
        } else {
            library = (try? NoteLibrary.standard()) ?? NoteLibrary(root: FileManager.default.temporaryDirectory.appending(path: "PenLens"))
            keychain = Keychain()
        }
        library.sweep()
        driveOnly = Self.setting("driveOnly", test: testFolder != nil).map(Self.truth) ?? false
        if let months = Self.setting("driveOnlyMonths", test: testFolder != nil).flatMap(Self.number),
           BackupReader.periods.contains(months) { driveOnlyMonths = months }
        if testFolder == nil, let data = UserDefaults.standard.data(forKey: "driveOnlyMarks"),
           let marks = try? JSONDecoder().decode(DriveOnlyMarks.self, from: data) { driveMarks = marks }
        if testFolder != nil {
            func list(_ key: String) -> Set<String> {
                Set(((Self.setting(key, test: true) as? String) ?? "").split(separator: ",").map(String.init))
            }
            driveMarks = DriveOnlyMarks(notes: list("driveOnlyNotes"), folders: list("driveOnlyFolders"))
        }
        if testFolder == nil {
            if let data = UserDefaults.standard.data(forKey: "syncSettings"), var saved = try? JSONDecoder().decode(MacSyncSettings.self, from: data) {
                saved.idleSeconds = min(300, max(5, saved.idleSeconds / 5 * 5))
                syncSettings = saved
            }
            pendingTrigger = UserDefaults.standard.string(forKey: "pendingSyncTrigger").flatMap(SyncTrigger.init(rawValue:))
            if let pendingTrigger, !syncSettings.allows(pendingTrigger) { remember(nil) }
        }
        path.pathUpdateHandler = { [weak self] path in
            let up = path.status == .satisfied
            let costly = path.isExpensive || path.isConstrained || path.usesInterfaceType(.cellular)
            Task { @MainActor in
                guard let self else { return }
                let wasWaiting = self.syncWaitReason != nil
                self.online = up
                self.metered = costly
                self.applySyncNetwork(wasWaiting: wasWaiting)
            }
        }
        path.start(queue: DispatchQueue(label: "kr.penlens.mac.path"))
        reloadNotes()
        NotificationCenter.default.addObserver(forName: NoteLibrary.didEdit, object: nil, queue: nil) { [weak self] notification in
            guard let root = notification.userInfo?["root"] as? String, let id = notification.userInfo?["id"] as? String else { return }
            Task { @MainActor [weak self] in
                guard let self, self.library.root.path == root else { return }
                self.localChanges = true
                self.reloadNote(id)
            }
        }
        lastSync = testFolder == nil ? UserDefaults.standard.object(forKey: "lastSync") as? Date : nil
        if testFolder == nil, let client {
            if keychain.refreshToken() != nil {
                auth = DriveAuth(client: client, store: keychain)
                link = .connected(UserDefaults.standard.string(forKey: "account") ?? "")
            } else {
                link = .signedOut
            }
        }
        timer = Timer.scheduledTimer(withTimeInterval: 10, repeats: true) { _ in Task { @MainActor in
            let shown = NSApp.windows.contains { $0.isVisible && $0.occlusionState.contains(.visible) }
            let interval: TimeInterval = (NSApp.isActive || shown) && !self.openNotes.isEmpty ? 10 : 30
            guard Date() >= self.pollAfter, Date().timeIntervalSince(self.lastPoll) >= interval else { return }
            self.lastPoll = Date()
            await self.refresh(manual: false)
        } }
        NSWorkspace.shared.notificationCenter.addObserver(forName: NSWorkspace.screensDidSleepNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor in await self?.sync(on: .screenOff) }
        }
        NotificationCenter.default.addObserver(forName: NSApplication.didResignActiveNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor in await self?.sync(on: .leave) }
        }
        NotificationCenter.default.addObserver(forName: NSWindow.willCloseNotification, object: nil, queue: .main) { [weak self] note in
            guard let closed = note.object as? NSWindow else { return }
            Task { @MainActor in
                if closed.canBecomeMain && !NSApp.windows.contains(where: { $0 !== closed && $0.isVisible && $0.canBecomeMain }) {
                    await self?.sync(on: .leave)
                }
            }
        }
        NSWorkspace.shared.notificationCenter.addObserver(forName: NSWorkspace.didWakeNotification, object: nil, queue: .main) { _ in
            Task { @MainActor in if Date() >= self.pollAfter { await self.refresh(manual: false) } }
        }
        NotificationCenter.default.addObserver(forName: NSApplication.didBecomeActiveNotification, object: nil, queue: .main) { _ in
            Task { @MainActor in
                if Date() >= self.pollAfter && Date().timeIntervalSince(self.lastPoll) >= 10 { self.lastPoll = Date(); await self.refresh(manual: false) }
            }
        }
        if testFolder == nil { Task { await updater.checkAutomatically() } }
        Task { await refresh(manual: false) }
    }

    private(set) var folders: [String] = []
    private(set) var trashedNotes: [LocalNote] = []

    private typealias Listing = (notes: [LocalNote], folders: [String], trash: [LocalNote])
    @ObservationIgnored private let reads = FreshRead()

    func reloadNotes() { show(Self.listing(library)) }

    private func refreshNotes() async {
        let library = library
        if await !reads.read({ Self.listing(library) }, apply: { show($0) }) { reloadNotes() }
    }

    private nonisolated static func listing(_ library: NoteLibrary) -> Listing {
        let found = library.listing()
        return (found.notes.sorted(by: NoteOrder.newer), found.folders, found.trash.sorted(by: NoteOrder.newer))
    }

    private func show(_ listing: Listing) {
        reads.changed()
        notes = listing.notes
        folders = listing.folders
        trashedNotes = listing.trash
        gatherTags(nil)
        let kept = LibraryTextIndex.kept(notes + trashedNotes)
        Task { await LibraryTextIndex.shared.keep(only: kept) }
    }

    private(set) var noteTags: [String: [String]] = [:]
    @ObservationIgnored private var tagStamps: [String: String] = [:]
    @ObservationIgnored private var tagTask: Task<Void, Never>?

    private func gatherTags(_ id: String?) {
        let wanted = (notes + trashedNotes).filter { id == nil || $0.id == id }
        let library = library, before = tagTask
        tagTask = Task { @MainActor [weak self] in
            await before?.value
            guard let self else { return }
            let known = self.tagStamps, previous = self.noteTags
            let (tags, stamps) = await Task.detached(priority: .utility) { () -> ([String: [String]], [String: String]) in
                var tags: [String: [String]] = [:], stamps: [String: String] = [:]
                for note in wanted {
                    let stamp = note.tagStamp
                    let found = known[note.id] == stamp ? previous[note.id] ?? [] : note.tags()
                    if !found.isEmpty { tags[note.id] = found }
                    stamps[note.id] = stamp
                }
                return (tags, stamps)
            }.value
            if let id {
                if self.noteTags[id] != tags[id] { self.noteTags[id] = tags[id] }
                self.tagStamps[id] = stamps[id]
            } else {
                if self.noteTags != tags { self.noteTags = tags }
                self.tagStamps = stamps
            }
            self.paintTags()
        }
    }

    private(set) var tagColors: [String: Int] = [:]

    private func paintTags() {
        let shown = Set(notes.map(\.id))
        var here: [String] = [], trash: [String] = []
        for (id, tags) in noteTags { if shown.contains(id) { here += tags } else { trash += tags } }
        let table = NoteTags.colorTable(NoteTags.distinct(here) + NoteTags.distinct(trash), count: Pal.tagColorCount)
        if table != tagColors { tagColors = table }
    }

    func reloadNote(_ id: String) {
        reads.changed()
        let previousFolder = notes.first { $0.id == id }?.folder
        guard let note = library.note(id: id) else {
            notes.removeAll { $0.id == id }
            trashedNotes.removeAll { $0.id == id }
            if previousFolder != nil { folders = library.folders(visibleNotes: notes) }
            gatherTags(id)
            return
        }
        if trashedNotes.contains(where: { $0.id == id }) { NoteOrder.place(note, in: &trashedNotes) } else { NoteOrder.place(note, in: &notes) }
        if previousFolder != note.folder { folders = library.folders(visibleNotes: notes) }
        gatherTags(id)
    }

    func useClientFile(_ url: URL) {
        do {
            let client = try OAuthClient(file: try Data(contentsOf: url))
            try keychain.setClient(client)
            if link == .needsClient { link = .signedOut }
            message = nil
        } catch {
            message = uiError(error)
        }
    }

    func forgetClient() {
        cancelSignIn()
        signOut()
        try? keychain.setClient(nil)
        link = clientIsBuiltIn ? .signedOut : .needsClient
    }

    func signIn() async {
        guard let client, pending == nil else { return }
        message = nil
        link = .connecting
        do {
            let pending = try await PendingSignIn.start(client: client)
            self.pending = pending
            NSWorkspace.shared.open(pending.url)
            let auth = try await pending.finish(store: keychain)
            self.pending = nil
            self.auth = auth
            let account = (try? await DriveSource(auth: auth).account()) ?? ""
            UserDefaults.standard.set(account, forKey: "account")
            link = .connected(account)
            NSApp.activate()
            await refresh(manual: false)
        } catch {
            pending = nil
            link = keychain.refreshToken() == nil ? .signedOut : link
            if (error as? DriveAuthError) != .cancelled { message = uiError(error) }
        }
    }

    func cancelSignIn() {
        pending?.cancel()
        pending = nil
        if link == .connecting { link = .signedOut }
    }

    func signOut() {
        noteSync?.stop(); noteSync = nil; receiveReader = nil; remember(nil)
        desk?.stop(); desk = nil; deskAccount = nil
        try? keychain.setRefreshToken(nil)
        keychain.forgetKey()
        auth = nil
        UserDefaults.standard.removeObject(forKey: "account")
        backup = .empty
        if link != .needsClient { link = .signedOut }
    }

    private var source: RemoteSource? {
        if let testFolder {
            let folder = FolderSource(root: testFolder)
            let rate = UserDefaults.standard.integer(forKey: "PenLensFolderRate")
            return rate > 0 ? SlowFolder(folder: folder, rate: rate) : folder
        }
        return auth.map { DriveSource(auth: $0) }
    }

    private func remember(_ trigger: SyncTrigger?) {
        guard trigger != pendingTrigger else { return }
        pendingTrigger = trigger
        if testFolder == nil { UserDefaults.standard.set(trigger?.rawValue, forKey: "pendingSyncTrigger") }
    }

    private func applySyncNetwork(wasWaiting: Bool) {
        let waiting = syncWaitReason != nil
        noteSync?.setPaused(waiting)
        if wasWaiting && !waiting && Date() >= pollAfter {
            lastPoll = Date()
            Task { await refresh(manual: false) }
        }
    }

    func refresh(manual: Bool = true) async {
        if manual { await sync(on: .manual) }
        else if activeSync == nil, syncWaitReason == nil, let trigger = syncSettings.triggerForPoll(pending: pendingTrigger) {
            await sync(on: trigger, replay: pendingTrigger != nil)
        }
    }

    func sync(on trigger: SyncTrigger, replay: Bool = false) async {
        guard syncSettings.allows(trigger), case .connected = link else { return }
        if trigger != .idle && !replay {
            NotificationCenter.default.post(name: .flushPenLensTyping, object: nil)
            remember(trigger)
        }
        if let reason = syncWaitReason {
            if trigger == .manual && !replay { toast = reason }
            return
        }
        while let activeSync {
            if trigger == .idle { return }
            await activeSync.value
        }
        guard syncSettings.allows(trigger), syncWaitReason == nil, let source, !bringing else { return }
        let task = Task { @MainActor in
            defer { activeSync = nil }
            await perform(trigger, source: source)
        }
        activeSync = task
        await task.value
    }

    private func perform(_ trigger: SyncTrigger, source: any RemoteSource) async {
        let manual = trigger == .manual
        checking = true
        let showCheck = manual || lastReport == nil
        if showCheck { syncing = true }
        defer { checking = false; if syncing { syncing = false }; if progress != nil { progress = nil } }
        let reader = receiveReader ?? BackupReader(source: source, library: library, keys: keychain)
        receiveReader = reader
        let force = trigger != .idle || (localChanges && !(source is any RemoteDestination))
        localChanges = false
        do {
            if noteSync == nil, let destination = source as? any RemoteDestination {
                noteSync = NoteSync(source: destination, library: library, keys: keychain, idleDelay: syncSettings.idleDelay,
                                    onPublished: { [weak self] ids in
                                        ids.forEach { self?.reloadNote($0) }
                                    }) { [weak self] error in self?.message = uiMessage(error) }
            }
            if trigger != .idle {
                try await noteSync?.flushNow()
                guard syncWaitReason == nil, case .connected = link else { return }
            }
            let leave = driveOnly || !driveMarks.isEmpty
                ? BackupReader.LeavePolicy(months: driveOnly ? driveOnlyMonths : nil, keep: keptHere(), marks: driveMarks,
                                           held: Set(openNotes.values))
                : nil
            let policy = leave.flatMap { BackupReader.idle(notes, policy: $0).isEmpty ? nil : $0 }
            let fresh = try await reader.poll(force: force, progress: { done, total in
                guard total > 0 else { return }
                Task { @MainActor in
                    guard self.checking else { return }
                    self.syncing = true; self.progress = (done, total)
                }
            }, leave: policy)
            if pollFailures >= 3 { message = nil }
            pollFailures = 0; pollAfter = .distantPast
            guard let report = fresh else {
                if syncWaitReason == nil, let desk, desk.lastError != nil { await desk.refresh() }
                return
            }
            if report.left > 0 { toast = uiText("sync.moved_unused_notes_to_drive_only_storage", Int64(report.left)) }
            let changed = report.added > 0 || report.updated > 0 || report.removed > 0 || report.left > 0
            if trigger == .idle {
                noteSync?.poll(reviewLibrary: changed || backup != report.state || !report.failed.isEmpty)
            } else if report.failed.isEmpty && pendingTrigger == trigger {
                remember(nil)
            }
            if showCheck || changed || backup != report.state {
                lastSync = Date()
                if testFolder == nil { UserDefaults.standard.set(lastSync, forKey: "lastSync") }
            }
            if backup != report.state { backup = report.state }
            if lastReport != report { lastReport = report }
            message = report.failed.isEmpty ? nil : uiText("sync.cannot_download_notes", Int64(report.failed.count), "\(uiFailure(report.failed.values.first ?? ""))")
            if manual || changed { await refreshNotes() }
            if syncWaitReason == nil, let desk = transcriptionDesk() { await desk.refresh() }
            if testFolder == nil && syncWaitReason == nil { Task { await updater.checkAutomatically() } }
            return
        } catch RemoteError.signedOut {
            signOut()
            message = uiError(RemoteError.signedOut)
        } catch BackupFormatError.unsupportedCatalog {
            pollAfter = .distantFuture; message = uiError(BackupFormatError.unsupportedCatalog)
        } catch RemoteError.blocked(let detail) {
            pollAfter = .distantFuture; message = uiMessage(detail)
        } catch {
            pollFailures += 1
            let delay = min(pow(2, Double(min(pollFailures, 6))) + Double.random(in: 0...1), 64)
            pollAfter = Date().addingTimeInterval(delay)
            if case RemoteError.retryAfter(_, let seconds) = error { pollAfter = Date().addingTimeInterval(max(delay, seconds)) }
            else if manual || pollFailures >= 3 { message = uiError(error) }
        }
        await refreshNotes()
    }

    func unlock(_ passphrase: String) async throws {
        guard let source else { throw RemoteError.signedOut }
        try await BackupReader(source: source, library: library, keys: keychain).unlock(passphrase: passphrase)
        noteSync?.retry()
        await refresh(manual: false)
    }

    func continueWithoutEncryption() async {
        keychain.forgetKey()
        noteSync?.retry()
        await refresh(manual: false)
    }

    func transcriptionDesk() -> TranscriptionDesk? {
        guard testFolder == nil, case .connected(let account) = link, let source else { return nil }
        if let desk, deskAccount == account { return desk }
        desk?.stop()
        let reader = BackupReader(source: source, library: library, keys: keychain)
        let tag = SHA256.hash(data: Data(account.utf8)).prefix(8).map { String(format: "%02x", $0) }.joined()
        let cache = library.root.deletingLastPathComponent().appending(path: "Transcripts/\(tag)")
        let made = TranscriptionDesk(reader: reader, cacheDirectory: cache)
        made.acceptRequests = acceptTranscriptions
        desk = made
        deskAccount = account
        return made
    }

    var acceptTranscriptions = UserDefaults.standard.object(forKey: "acceptTranscriptions") as? Bool ?? true {
        didSet {
            UserDefaults.standard.set(acceptTranscriptions, forKey: "acceptTranscriptions")
            desk?.acceptRequests = acceptTranscriptions
        }
    }

    var awayCount: Int { notes.filter(\.driveOnly).count }

    func setDriveOnly(_ on: Bool) {
        guard on != driveOnly else { return }
        driveOnly = on
        if testFolder == nil { UserDefaults.standard.set(on, forKey: "driveOnly") }
        if on { Task { await refresh(manual: false) } }
    }

    func setDriveOnlyMonths(_ months: Int) {
        guard months != driveOnlyMonths, BackupReader.periods.contains(months) else { return }
        driveOnlyMonths = months
        if testFolder == nil { UserDefaults.standard.set(months, forKey: "driveOnlyMonths") }
        if driveOnly { Task { await refresh(manual: false) } }
    }

    func setDriveMarks(_ marks: DriveOnlyMarks) {
        guard marks != driveMarks else { return }
        let more = !marks.notes.isSubset(of: driveMarks.notes) || !marks.folders.isSubset(of: driveMarks.folders)
        driveMarks = marks
        if testFolder == nil, let data = try? JSONEncoder().encode(marks) { UserDefaults.standard.set(data, forKey: "driveOnlyMarks") }
        if more { Task { await refresh(manual: false) } }
    }

    private func keptHere() -> Set<String> {
        Set((UserDefaults.standard.string(forKey: "favorites") ?? "").split(separator: "\n").map(String.init)).union(openNotes.values)
    }

    func markOpened(_ note: LocalNote) {
        library.markOpened(id: note.id)
    }

    func bringBack(_ note: LocalNote, progress: @escaping @Sendable (Int64, Int64) -> Void) async throws -> LocalNote {
        let reader = try await startBringing()
        defer { bringing = false }
        do {
            let back = try await reader.bringBack(id: note.id, progress: progress)
            library.markOpened(id: back.id)
            await refreshNotes()
            return back
        } catch {
            await refreshNotes()
            if case RemoteError.signedOut = error { signOut() }
            throw error
        }
    }

    func bringAllBack(step: @escaping @Sendable (Int, Int) -> Void) async -> String {
        let reader: BackupReader
        do { reader = try await startBringing() } catch { return DriveOnlyText.failure(error, received: 0) }
        defer { bringing = false }
        let (brought, missed) = await reader.bringAllBack(staying: driveMarks, step: step)
        await refreshNotes()
        if missed == 0 { return uiText("sync.downloaded_notes_to_this_mac", Int64(brought)) }
        return uiText("sync.downloaded_cannot_download_select_a_note_for_details", "\(brought)", "\(missed)")
    }

    private func startBringing() async throws -> BackupReader {
        while bringing { try await Task.sleep(for: .milliseconds(50)) }
        guard case .connected = link, let source else { throw DriveOnlyText.NotConnected() }
        if testFolder == nil && !online { throw DriveOnlyText.Offline() }
        bringing = true
        return BackupReader(source: source, library: library, keys: keychain)
    }

    private static func setting(_ key: String, test: Bool) -> Any? {
        test ? UserDefaults.standard.volatileDomain(forName: UserDefaults.argumentDomain)[key] : UserDefaults.standard.object(forKey: key)
    }

    private static func truth(_ value: Any) -> Bool {
        if let on = value as? Bool { return on }
        return ["yes", "true", "1"].contains((value as? String)?.lowercased() ?? "")
    }

    private static func number(_ value: Any) -> Int? { (value as? Int) ?? (value as? String).flatMap { Int($0) } }
}
