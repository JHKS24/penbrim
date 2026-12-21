import AppKit
import PenLensSync
import SwiftUI
import UniformTypeIdentifiers

@MainActor @Observable
final class PDFImporter {
    struct Job: Identifiable {
        let id = UUID()
        let file: URL
        let folder: String
        var failure: String?
        var shown = false
        var title: String { file.deletingPathExtension().lastPathComponent }
    }

    private(set) var job: Job?
    @ObservationIgnored private var task: Task<Void, Never>?
    @ObservationIgnored var showLibrary: (() -> Void)?

    func start(_ file: URL, folder: String, model: AppModel, overlays: Overlays, open: @escaping (LocalNote) -> Void) {
        task?.cancel()
        let next = Job(file: file, folder: folder)
        job = next
        let id = next.id
        task = Task { @MainActor [weak self] in
            let reveal = Task { @MainActor [weak self] in
                try? await Task.sleep(for: .milliseconds(400))
                if !Task.isCancelled, self?.job?.id == id { self?.job?.shown = true }
            }
            defer { reveal.cancel() }
            do {
                let note = try await model.importPDF(file, title: next.title, in: folder)
                model.reloadNotes()
                guard let self else { return }
                if self.job?.id == id {
                    self.job = nil
                    open(note)
                }
                overlays.notify(uiText("%@를 가져왔어요.", file.lastPathComponent), action: uiText("보관함 보기")) { [weak self] in
                    self?.showLibrary?()
                }
            } catch {
                guard let self, self.job?.id == id else { return }
                if error is CancellationError { self.job = nil; return }
                self.job?.failure = uiError(error)
                self.job?.shown = true
            }
        }
    }

    func cancel() { task?.cancel() }

    func close() {
        task?.cancel()
        task = nil
        job = nil
    }

    func pickAnother(model: AppModel, overlays: Overlays, open: @escaping (LocalNote) -> Void) {
        let folder = job?.folder ?? ""
        let panel = NSOpenPanel()
        panel.allowedContentTypes = [.pdf]
        panel.allowsMultipleSelection = false
        panel.prompt = uiText("library.import")
        guard panel.runModal() == .OK, let url = panel.url else { return }
        start(url, folder: folder, model: model, overlays: overlays, open: open)
    }
}

struct PDFImportScreen: View {
    let importer: PDFImporter
    let open: (LocalNote) -> Void
    @Environment(AppModel.self) private var model
    @Environment(Overlays.self) private var overlays
    @Environment(\.backRouter) private var backRouter
    @Environment(\.titleInset) private var titleInset
    @State private var tools = EditState()

    var body: some View {
        let job = importer.job
        VStack(spacing: 0) {
            header(job)
                .frame(height: 56)
                .padding(.leading, 6).padding(.trailing, 8)
                .padding(.top, titleInset)
                .background(Pal.paper)
            Rectangle().fill(Pal.border).frame(height: 1)
            EditToolbar(state: tools, act: { _ in }, recordingOpen: .constant(false), covered: true)
                .opacity(0.35)
                .allowsHitTesting(false)
                .accessibilityHidden(true)
            Rectangle().fill(Pal.border).frame(height: 1)
            ZStack {
                Pal.canvas
                if let job { middle(job) }
            }
        }
        .background(Pal.canvas)
        .onAppear { backRouter?.set("pdf-import") { leave(); return true } }
        .onDisappear { backRouter?.remove("pdf-import") }
    }

    private func leave() {
        if importer.job?.failure == nil { importer.cancel() } else { importer.close() }
    }

    private func header(_ job: PDFImporter.Job?) -> some View {
        HStack(spacing: 0) {
            IconButton(icon: "ic_arrow_left", help: job?.failure == nil ? uiText("c.cancel") + " (Esc)" : uiText("보관함으로") + " (Esc)", box: 36, size: 20) { leave() }
            Icon(name: "ic_panel_left", size: 20, tint: Pal.ink).frame(width: 36, height: 36).opacity(0.35)
                .padding(.leading, 4)
            VStack(alignment: .leading, spacing: 0) {
                Text(job?.title ?? "").font(.system(size: 15, weight: .semibold)).foregroundStyle(Pal.ink).lineLimit(1).truncationMode(.middle)
                    .padding(.horizontal, 6).frame(height: 25)
                Text(job?.failure == nil ? uiText("PDF 불러오는 중") : uiText("PDF 열기 실패")).font(.system(size: 11)).foregroundStyle(Pal.quiet)
                    .lineLimit(1).padding(.horizontal, 6)
            }
            .padding(.leading, 4).padding(.trailing, 8)
            Spacer(minLength: 0)
            HStack(spacing: 0) {
                Icon(name: "ic_layout_grid", size: 18, tint: Pal.ink).frame(width: 40, height: 40)
                    .background(RoundedRectangle(cornerRadius: 8).fill(Pal.neutral))
                    .padding(.trailing, 8)
                ForEach(["ic_bookmark", "ic_book_open"], id: \.self) {
                    Icon(name: $0, size: 20, tint: Pal.ink).frame(width: 36, height: 36)
                }
                BrimMark(size: 20, tint: Pal.ink).frame(width: 48, height: 36)
                    .background(RoundedRectangle(cornerRadius: 8).fill(Pal.neutral))
                    .padding(.horizontal, 4)
                Icon(name: "ic_ellipsis_vertical", size: 20, tint: Pal.ink).frame(width: 36, height: 36)
            }
            .opacity(0.35)
            .accessibilityHidden(true)
        }
    }

    @ViewBuilder private func middle(_ job: PDFImporter.Job) -> some View {
        if let failure = job.failure {
            EmptyState(icon: "ic_file_x", title: uiText("PDF를 열 수 없어요"), message: failure, failure: true) {
                ActionButton(label: uiText("다른 PDF 선택"), kind: .primary) { importer.pickAnother(model: model, overlays: overlays, open: open) }
                ActionButton(label: uiText("보관함으로")) { importer.close() }
            }
        } else {
            EmptyState(icon: "ic_file_text", title: uiText("PDF를 불러오는 중"), message: job.file.lastPathComponent) {
                VStack(spacing: 12) {
                    LoadingBar()
                    ActionButton(label: uiText("c.cancel")) { importer.cancel() }
                }
            }
        }
    }
}

private struct LoadingBar: View {
    @Environment(\.accessibilityReduceMotion) private var still

    var body: some View {
        TimelineView(.animation(minimumInterval: 1.0 / 60, paused: still)) { context in
            let phase = context.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 1.4) / 1.4
            GeometryReader { box in
                let piece = box.size.width * 0.3
                ZStack(alignment: .leading) {
                    Capsule().fill(Pal.border)
                    Capsule().fill(Pal.accent).frame(width: piece)
                        .offset(x: still ? (box.size.width - piece) / 2 : (box.size.width + piece) * phase - piece)
                }
                .clipShape(Capsule())
            }
        }
        .frame(width: 230, height: 3)
        .accessibilityElement()
        .accessibilityLabel(uiText("PDF를 불러오는 중"))
        .accessibilityAddTraits(.updatesFrequently)
    }
}
