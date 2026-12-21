import AppKit
import Combine
import Foundation

@MainActor public final class AppUpdater: ObservableObject {
    public enum State: Equatable, Sendable {
        case idle
        case checking
        case downloading(fraction: Double)
        case ready(version: String, build: Int64)
        case upToDate
        case failed(message: String)

        public var message: String {
            switch self {
            case .idle: "앱 업데이트를 자동으로 확인해요."
            case .checking: "업데이트를 확인하고 있어요."
            case .downloading(let fraction): "업데이트를 받고 있어요. \(Int(fraction * 100))%"
            case .ready(let version, let build): "\(version) 빌드 \(build)을 받았어요. 설치할 준비가 됐어요."
            case .upToDate: "최신 버전을 사용 중이에요."
            case .failed(let message): message
            }
        }
    }

    @Published public private(set) var state: State = .idle
    private let releases: any MacReleaseSource
    private let running: URL
    private let cache: URL
    private let defaults: UserDefaults?
    private let now: @Sendable () -> Date
    private var lastCheck: Date?
    private var busy = false
    private var ready: Ready?
    static let interval: TimeInterval = 30 * 60
    private static let lastKey = "appUpdate.lastGitHubCheck"
    private struct Ready: Sendable {
        let release: MacRelease
        let bundle: URL
        let directory: URL
        let verifier: AppUpdateVerifier
    }

    public convenience init() {
        let source: any MacReleaseSource = MacGitHubReleases()
        self.init(releases: source, running: Bundle.main.bundleURL,
                  cache: FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
                    .appending(path: "kr.penbrim.mac/Update"), defaults: .standard)
    }

    init(releases: any MacReleaseSource, running: URL, cache: URL, defaults: UserDefaults?, now: @escaping @Sendable () -> Date = { Date() }) {
        self.releases = releases; self.running = running; self.cache = cache; self.defaults = defaults; self.now = now
        lastCheck = defaults?.object(forKey: Self.lastKey) as? Date
    }

    public static let personal = false

    public func check() async { await performCheck(automatic: false) }

    public func checkAutomatically() async { await performCheck(automatic: true) }

    private func performCheck(automatic: Bool) async {
        guard !busy else { return }
        let date = now()
        if automatic, let lastCheck, (0..<Self.interval).contains(date.timeIntervalSince(lastCheck)) { return }
        lastCheck = date; defaults?.set(date, forKey: Self.lastKey)
        busy = true; state = .checking
        defer { busy = false }
        var staging: URL?
        do {
            let installed = try UpdateBundleInfo(running)
            guard let release = try await releases.latest(), release.entry.build > installed.build else {
                discardReady(); state = .upToDate; return
            }
            if let ready, ready.release == release {
                state = .ready(version: release.entry.version, build: release.entry.build); return
            }
            let verifier = try AppUpdateVerifier(running: running)
            try verifier.requireWritableLocation()
            try FileManager.default.createDirectory(at: cache, withIntermediateDirectories: true)
            let directory = cache.appending(path: "candidate-\(UUID().uuidString)")
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
            staging = directory
            let zip = directory.appending(path: MacUpdateEntry.file)
            state = .downloading(fraction: 0)
            try await releases.download(release, to: zip) { [weak self] fraction in
                Task { @MainActor in
                    if case .downloading = self?.state { self?.state = .downloading(fraction: min(1, max(0, fraction))) }
                }
            }
            let bundle = try await Task.detached {
                try AppUpdateInstaller.prepare(zip: zip, directory: directory, entry: release.entry, verifier: verifier)
            }.value
            discardReady()
            ready = Ready(release: release, bundle: bundle, directory: directory, verifier: verifier)
            staging = nil
            state = .ready(version: release.entry.version, build: release.entry.build)
        } catch {
            discardReady()
            state = .failed(message: Self.failure(error))
        }
        if let staging { ErrorLog.attempt("update.staging") { try FileManager.default.removeItem(at: staging) } }
    }

    public func installAndRelaunch() async {
        guard !busy, let ready else { return }
        busy = true; state = .checking
        defer { busy = false }
        do {
            try await Task.detached {
                try AppUpdateInstaller.replace(bundle: ready.bundle, entry: ready.release.entry, verifier: ready.verifier)
            }.value
            discardReady()
            RunLoop.main.perform {
                MainActor.assumeIsolated { NSApplication.shared.terminate(nil) }
            }
        } catch {
            discardReady()
            state = .failed(message: Self.failure(error))
        }
    }

    private func discardReady() {
        if let ready { ErrorLog.attempt("update.staging") { try FileManager.default.removeItem(at: ready.directory) } }
        ready = nil
    }
    private static func failure(_ error: Error) -> String {
        if let error = error as? any CodedError { return error.errorText() }
        if case UpdateHTTP.Failure.status(let code) = error {
            return "GitHub 업데이트에 연결하지 못했어요. HTTP \(code)"
        }
        if error is CancellationError { return "업데이트를 중단했어요." }
        return "업데이트를 확인하거나 저장하지 못했어요. 인터넷 연결과 앱 폴더 권한을 확인해 주세요."
    }
}
