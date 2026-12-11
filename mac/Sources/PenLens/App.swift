import AppKit
import PenLensSync
import SwiftUI

@main
struct PenLensApp: App {
    @NSApplicationDelegateAdaptor(SyncTermination.self) private var termination
    @State private var boot = Boot()
    @State private var overlays = Overlays()
    @State private var favorites = Favorites()
    @State private var darkScreen = DarkScreen()

    init() {
        ScreenMode.current.apply()
    }

    var body: some Scene {
        Window("Penbrim", id: "main") {
            Group {
                if let model = boot.model, let ai = boot.ai {
                    RootView()
                        .onAppear { termination.model = model }
                        .environment(model)
                        .environment(overlays)
                        .environment(favorites)
                        .environment(ai)
                } else {
                    BootView(waiting: boot.waiting)
                }
            }
            .environment(\.locale, InterfaceLanguage.shared.locale)
            .onReceive(NotificationCenter.default.publisher(for: NSLocale.currentLocaleDidChangeNotification)) { _ in InterfaceLanguage.shared.systemChanged() }
            .focusEffectDisabled()
            .frame(minWidth: 880, minHeight: 560)
        }
        .windowStyle(.hiddenTitleBar)
        .commands {
            CommandGroup(replacing: .newItem) {}
            CommandMenu(uiText("common.note")) {
                Button(uiText("library.refresh")) { Task { await boot.model?.refresh() } }
                    .keyboardShortcut("r")
                    .disabled(boot.model?.syncing ?? true)
            }
            CommandGroup(after: .toolbar) { NoteColorsCommand(screen: darkScreen) }
        }
        Settings {
            if let model = boot.model, let ai = boot.ai {
                SettingsWindow()
                    .environment(\.locale, InterfaceLanguage.shared.locale)
                    .environment(model)
                    .environment(ai)
                    .focusEffectDisabled()
                    .frame(width: 960, height: 680)
            }
        }
        .windowStyle(.hiddenTitleBar)
    }
}

@MainActor final class SyncTermination: NSObject, NSApplicationDelegate {
    weak var model: AppModel?
    static let quitSyncLimit: Duration = .seconds(8)
    private var quitting: UUID?

    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
        guard let model, model.syncSettings.allows(.quit), case .connected = model.link else { return .terminateNow }
        sender.keyWindow?.makeFirstResponder(nil)
        let token = UUID()
        quitting = token
        Task { await model.sync(on: .quit); self.finish(token, sender) }
        Task { try? await Task.sleep(for: Self.quitSyncLimit); self.finish(token, sender) }
        return .terminateLater
    }

    private func finish(_ token: UUID, _ sender: NSApplication) {
        guard quitting == token else { return }
        quitting = nil
        sender.reply(toApplicationShouldTerminate: true)
    }
}

@MainActor @Observable
final class Boot {
    private(set) var model: AppModel?
    private(set) var ai: AIModel?
    private(set) var waiting = false

    init() {
        let keychain = Keychain()
        guard !keychain.settled else { start(); return }
        Task {
            let slow = Task { try? await Task.sleep(for: .milliseconds(700)); if !Task.isCancelled { waiting = true } }
            await Task.detached(priority: .userInitiated) { keychain.settle() }.value
            slow.cancel()
            start()
        }
    }

    private func start() {
        let app = AppModel()
        model = app
        ai = AIModel(libraryRoot: app.library.root)
    }
}

struct BootView: View {
    let waiting: Bool

    var body: some View {
        VStack(spacing: 12) {
            Icon(name: "penlens", size: 40, tint: nil)
            if waiting {
                Text(uiText("app.moving_saved_connections")).font(.pen(18, true)).foregroundStyle(Pal.ink)
                Text(uiText("app.if_keychain_asks_enter_your_mac_login_password_and"))
                    .font(.pen(14)).foregroundStyle(Pal.muted).multilineTextAlignment(.center)
                    .fixedSize(horizontal: false, vertical: true).frame(maxWidth: 420)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Pal.bg)
    }
}

struct RootView: View {
    @Environment(AppModel.self) private var model
    @Environment(Overlays.self) private var overlays
    @Environment(AIModel.self) private var ai
    @State private var shelf = Shelf.all
    @State private var openID: String?
    @State private var fullScreen = false

    var body: some View {
        ZStack {
            if model.notes.isEmpty && !isConnected {
                ConnectView()
            } else if let note = model.notes.first(where: { $0.id == openID }) {
                NoteScreen(note: note, openRecordNote: { target in
                    if target.id != note.id { DriveOnlyFlow(model: model, overlays: overlays).withContent(target) { open($0) } }
                }) { model.markOpened(note); openID = nil }
                    .id(note.id)
            } else {
                LibraryScreen(shelf: $shelf) { note in
                    DriveOnlyFlow(model: model, overlays: overlays).withContent(note) { open($0) }
                }
            }
            OverlayLayer()
        }
        .coordinateSpace(name: "root")
        .background(WindowReader { window in
            BackRouter.shared.window = window
            DispatchQueue.main.async { if !(window.firstResponder is NSText) { window.makeFirstResponder(nil) } }
        })
        .onAppear {
            BackRouter.shared.overlays = overlays
            BackRouter.shared.install()
        }
        .ignoresSafeArea(.container, edges: .top)
        .background(Pal.bg)
        .environment(\.titleInset, fullScreen ? 0 : 28)
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.didEnterFullScreenNotification)) { _ in fullScreen = true }
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.didExitFullScreenNotification)) { _ in fullScreen = false }
        .onChange(of: model.message) { _, message in
            if let message { overlays.notify(message, action: uiText("range.close"), sticky: true) { model.message = nil } }
        }
        .onChange(of: model.toast) { _, toast in
            if let toast { overlays.notify(toast); model.toast = nil }
        }
        .onChange(of: openID) { old, id in
            model.openNote = id
            if let old, old != id { DispatchQueue.main.async { left(old) } }
        }
        .onChange(of: model.backup) { _, state in announce(state) }
        .onAppear { announce(model.backup) }
        .onReceive(NotificationCenter.default.publisher(for: .penLensAskPassphrase)) { _ in
            NSApp.windows.first { $0.identifier?.rawValue.hasPrefix("main") == true || $0.title == "Penbrim" }?.makeKeyAndOrderFront(nil)
            askPassphrase()
        }
        .onChange(of: model.notes.map(\.id)) { _, ids in
            if let openID, !ids.contains(openID) { self.openID = nil }
        }
        .onChange(of: model.folders) { _, folders in
            while !Shelf.reserved.contains(shelf) && !folders.contains(shelf) { shelf = Shelf.up(shelf) }
        }
    }

    private func left(_ id: String) {
        guard let fresh = model.freshNote, fresh.id == id else { return }
        model.freshNote = nil
        guard let note = model.library.note(id: id), note.kind == .note, note.name == fresh.name, note.pages <= 1,
              note.recordingItems().isEmpty, NoteContent(note: note).isBlank else { return }
        let space = ai.conversations.read(id)
        guard space.memories.isEmpty, space.conversations.allSatisfy({ $0.turns.isEmpty }) else { return }
        do { try model.purgeNotes([id]) } catch { overlays.notify(uiText("app.cannot_remove_the_empty_note_delete_it_from_the")) }
    }

    private func open(_ note: LocalNote) {
        model.markOpened(note)
        openID = note.id
    }

    private var isConnected: Bool {
        if case .connected = model.link { return true }
        return false
    }

    private func announce(_ state: BackupState) {
        switch state {
        case .locked:
            overlays.notify(uiText("app.your_tablet_backup_is_encrypted"), action: uiText("app.enter_passphrase"), sticky: true) { askPassphrase() }
        case .encryptionRemoved:
            overlays.notify(uiText("app.backup_encryption_was_turned_off_on_the_tablet"), action: uiText("app.continue_syncing"), sticky: true) {
                Task { await model.continueWithoutEncryption() }
            }
        default:
            break
        }
    }

    private func askPassphrase() {
        let form = PassphraseForm()
        overlays.show(DialogSpec(
            title: uiText("app.enter_sync_passphrase"),
            message: uiText("app.enter_the_passphrase_you_set_under_backup_and_sync"),
            content: AnyView(PassphraseField(form: form) { unlock(form) }),
            buttons: [DialogButton(label: uiText("c.cancel")) {},
                      DialogButton(label: uiText("app.ok"), keepOpen: true) { unlock(form) }]))
    }

    private func unlock(_ form: PassphraseForm) {
        guard !form.passphrase.isEmpty, !form.working else { return }
        form.working = true
        form.error = nil
        Task {
            do {
                try await model.unlock(form.passphrase)
                overlays.dialog = nil
            } catch {
                form.error = uiError(error)
            }
            form.working = false
        }
    }
}

@MainActor @Observable
final class PassphraseForm {
    var passphrase = ""
    var working = false
    var error: String?
}

struct PassphraseField: View {
    @Bindable var form: PassphraseForm
    let submit: () -> Void
    @FocusState private var focused: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            SecureField("", text: $form.passphrase, prompt: Text(uiText("app.sync_passphrase")).foregroundStyle(Pal.quiet))
                .textFieldStyle(.plain).font(.pen(16)).foregroundStyle(Pal.ink)
                .focused($focused)
                .onSubmit(submit)
                .padding(.horizontal, 16).frame(height: 44)
                .background(RoundedRectangle(cornerRadius: 22).fill(Pal.neutral))
            if form.working { ProgressView().controlSize(.small) }
            if let error = form.error { Text(error).font(.pen(13)).foregroundStyle(Pal.danger).fixedSize(horizontal: false, vertical: true) }
        }
        .padding(.horizontal, 24).padding(.bottom, 12)
        .onAppear { DispatchQueue.main.async { focused = true } }
    }
}
