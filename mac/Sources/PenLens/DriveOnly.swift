import AppKit
import PenLensSync
import SwiftUI

enum DriveOnlyText {
    static var offline: String { uiText("drive.connect_to_the_internet_to_download_this_note_then") }
    static var dropped: String { uiText("drive.the_connection_was_interrupted_check_it_and_try_downloading") }
    static var cancelled: String { uiText("drive.download_canceled_the_note_remains_on_drive") }
    static var notConnected: String { uiText("drive.reconnect_to_google_drive_to_download_this_note") }

    struct Offline: Error {}
    struct NotConnected: Error {}

    static func failure(_ error: Error, received: Int64) -> String {
        switch error {
        case is CancellationError: return cancelled
        case is Offline: return offline
        case is NotConnected: return notConnected
        case let remote as RemoteError:
            if case .offline = remote { return received > 0 ? dropped : offline }
            return uiError(remote)
        default: return uiError(error)
        }
    }

    static func size(_ bytes: Int64) -> String {
        if bytes < 1024 * 1024 { return "\((bytes + 1023) / 1024) KB" }
        if bytes < 1024 * 1024 * 1024 { return String(format: "%.1f MB", Double(bytes) / 1_048_576) }
        return String(format: "%.2f GB", Double(bytes) / 1_073_741_824)
    }
}

@MainActor
struct DriveOnlyFlow {
    let model: AppModel
    let overlays: Overlays

    func withContent(_ note: LocalNote, then: @escaping (LocalNote) -> Void) {
        guard note.driveOnly else { return then(note) }
        guard case .connected = model.link else { return overlays.notify(DriveOnlyText.notConnected) }
        if model.testFolder == nil && !model.online { return overlays.notify(DriveOnlyText.offline) }
        let shown = BringProgress()
        let model = self.model, overlays = self.overlays
        var spec = DialogSpec(title: uiText("drive.downloading_from_drive"),
                              content: AnyView(BringProgressView(name: note.name, progress: shown)), dismissable: false)
        let dialog = spec.id
        let task = Task { @MainActor in
            do {
                let back = try await model.bringBack(note) { done, total in
                    Task { @MainActor in shown.update(done, total) }
                }
                if overlays.dialog?.id == dialog { overlays.dialog = nil }
                then(back)
            } catch {
                if overlays.dialog?.id == dialog { overlays.dialog = nil }
                overlays.notify(DriveOnlyText.failure(error, received: shown.done))
            }
        }
        spec.buttons = [DialogButton(label: uiText("c.cancel"), role: .cancel) { task.cancel() }]
        overlays.show(spec)
    }

    func withContents(_ notes: [LocalNote], then: @escaping (_ ready: [LocalNote], _ missed: Int) -> Void) {
        let away = notes.filter(\.driveOnly)
        guard !away.isEmpty else { return then(notes, 0) }
        let here = notes.filter { !$0.driveOnly }
        let reachable: Bool = {
            guard case .connected = model.link else { return false }
            return model.testFolder != nil || model.online
        }()
        guard reachable else { return then(here, away.count) }
        let shown = BringProgress(), current = BringName(away[0].name)
        let model = self.model, overlays = self.overlays
        var spec = DialogSpec(title: uiText("drive.downloading_from_drive"),
                              content: AnyView(BringManyView(current: current, progress: shown)), dismissable: false)
        let dialog = spec.id
        let task = Task { @MainActor in
            var back: [String: LocalNote] = [:]
            for (index, note) in away.enumerated() {
                if Task.isCancelled { break }
                current.name = away.count > 1 ? "\(note.name) (\(index + 1)/\(away.count))" : note.name
                shown.done = 0; shown.total = 0
                if let fresh = try? await model.bringBack(note, progress: { done, total in
                    Task { @MainActor in shown.update(done, total) }
                }) { back[note.id] = fresh }
            }
            if overlays.dialog?.id == dialog { overlays.dialog = nil }
            guard let result = DriveBatch.ready(notes, brought: back, cancelled: Task.isCancelled) else {
                return overlays.notify(DriveOnlyText.cancelled)
            }
            then(result.ready, result.missed)
        }
        spec.buttons = [DialogButton(label: uiText("c.cancel"), role: .cancel) { task.cancel() }]
        overlays.show(spec)
    }
}

@MainActor @Observable
final class BringName {
    var name: String
    init(_ name: String) { self.name = name }
}

private struct BringManyView: View {
    let current: BringName
    let progress: BringProgress
    var body: some View { BringProgressView(name: current.name, progress: progress) }
}

@MainActor @Observable
final class BringProgress {
    var done: Int64 = 0
    var total: Int64 = 0

    func update(_ done: Int64, _ total: Int64) {
        self.done = max(self.done, done)
        self.total = total
    }
}

struct BringProgressView: View {
    let name: String
    let progress: BringProgress

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Text(name).font(.pen(15)).foregroundStyle(Pal.ink).lineLimit(2)
            Group {
                if progress.total > 0 {
                    ProgressView(value: Double(min(progress.done, progress.total)), total: Double(progress.total))
                } else {
                    ProgressView().progressViewStyle(.linear)
                }
            }
            .tint(Pal.accent)
            .padding(.top, 12)
            Text(amount).font(.pen(13)).foregroundStyle(Pal.muted)
                .padding(.top, 6)
                .accessibilityLabel(uiText("drive.downloaded", "\(amount)"))
        }
        .padding(.horizontal, 24)
        .padding(.bottom, 4)
    }

    private var amount: String {
        if progress.total > 0 { return "\(DriveOnlyText.size(progress.done)) / \(DriveOnlyText.size(progress.total))" }
        return progress.done > 0 ? DriveOnlyText.size(progress.done) : uiText("drive.connecting_to_drive")
    }
}

struct SlowFolder: RemoteSource {
    let folder: FolderSource
    let rate: Int

    func list() async throws -> [RemoteFile] { try await folder.list() }

    func download(_ file: RemoteFile, limit: Int64) async throws -> Data { try await folder.download(file, limit: limit) }

    func download(_ file: RemoteFile, limit: Int64, progress: @escaping @Sendable (Int64) -> Void) async throws -> Data {
        let data = try await folder.download(file, limit: limit)
        let piece = max(1, rate / 10)
        var sent = 0
        while sent < data.count {
            try await Task.sleep(for: .milliseconds(100))
            sent = min(data.count, sent + piece)
            progress(Int64(sent))
        }
        return data
    }
}
