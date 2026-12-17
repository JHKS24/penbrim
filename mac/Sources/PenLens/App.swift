import AppKit
import PenLensSync
import SwiftUI

@main
struct PenLensApp: App {
    @NSApplicationDelegateAdaptor(SyncTermination.self) private var termination
    @State private var boot = Boot()
    @State private var favorites = Favorites()
    @State private var darkScreen = DarkScreen()

    init() {
        ScreenMode.current.apply()
        TextUndoRelay.shared.start()
    }

    var body: some Scene {
        WindowGroup("Penbrim", id: "main", for: String.self) { $noteID in
            Group {
                if let model = boot.model, let ai = boot.ai {
                    RootView(openID: $noteID)
                        .onAppear { termination.model = model }
                        .environment(model)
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
            NewWindowCommand()
            CommandMenu(uiText("common.note")) {
                Button(uiText("library.refresh")) { Task { await boot.model?.refresh() } }
                    .keyboardShortcut("r")
                    .disabled((boot.model?.syncing ?? true) || MainWindows.shared.frontCovered)
            }
            CommandGroup(after: .toolbar) { NoteColorsCommand(screen: darkScreen) }
            SettingsCommand()
        }
    }
}

struct SettingsCommand: Commands {
    @Environment(\.openWindow) private var openWindow

    var body: some Commands {
        CommandGroup(replacing: .appSettings) {
            Button(uiText("set.title")) { open() }
                .keyboardShortcut(",")
        }
    }

    @MainActor private func open() {
        let windows = MainWindows.shared
        let hosts = windows.hosts.filter { $0.value.window != nil }
        if let target = hosts.first(where: { $0.value.window?.isKeyWindow == true })
            ?? hosts.first(where: { $0.key == windows.front })
            ?? hosts.first(where: { $0.value.window?.isVisible == true }) {
            target.value.window?.makeKeyAndOrderFront(nil)
            windows.settingsRequest = SettingsRequest(window: target.key)
            return
        }
        windows.settingsRequest = SettingsRequest(window: nil)
        if !NSApp.windows.contains(where: { $0.isVisible && $0.canBecomeMain }) { openWindow(id: "main") }
    }
}

struct SettingsRequest: Equatable {
    let id = UUID()
    let window: UUID?
}

struct NewWindowCommand: Commands {
    @Environment(\.openWindow) private var openWindow

    var body: some Commands {
        CommandGroup(replacing: .newItem) {
            Button(uiText("새 창")) { openWindow(id: "main") }
                .keyboardShortcut("n", modifiers: [.command, .option])
        }
    }
}

@MainActor @Observable
final class MainWindows {
    static let shared = MainWindows()
    var front: UUID?
    @ObservationIgnored var hosts: [UUID: WindowHost] = [:]
    @ObservationIgnored private var recent: [UUID] = []
    var settingsRequest: SettingsRequest?
    private var covered: Set<ObjectIdentifier> = []

    func register(_ token: UUID, _ host: WindowHost) {
        hosts[token] = host
        if !recent.contains(token) { recent.append(token) }
    }

    func makeFront(_ token: UUID) {
        if front != token { front = token }
        recent.removeAll { $0 == token }
        recent.append(token)
    }

    func close(_ token: UUID) {
        hosts[token] = nil
        recent.removeAll { $0 == token }
        if front == token { front = nil }
    }

    func isFront(_ token: UUID) -> Bool {
        let attached = Set(hosts.filter { $0.value.window != nil }.keys)
        let alive = attached.isEmpty ? Set(hosts.keys) : attached
        let key = hosts.first { $0.value.window?.isKeyWindow == true }?.key
        return FrontWindow.pick(front: front, recent: recent, key: key, alive: alive) == token
    }

    func setCovered(_ on: Bool, in window: NSWindow) {
        if on { covered.insert(ObjectIdentifier(window)) } else { covered.remove(ObjectIdentifier(window)) }
    }

    func isCovered(_ window: NSWindow?) -> Bool { window.map { covered.contains(ObjectIdentifier($0)) } ?? false }

    var frontCovered: Bool { isCovered(front.flatMap { hosts[$0]?.window }) }
}

final class WindowHost {
    weak var window: NSWindow?
    weak var responder: NSResponder?
}

@MainActor enum CoverFocus {
    static func change(_ on: Bool, blocks: Bool, window: NSWindow, host: WindowHost) {
        if on {
            let responder = window.firstResponder
            host.responder = (responder as? NSText)?.isFieldEditor == true ? nil : responder
            if blocks { window.makeFirstResponder(nil) }
        } else if let view = host.responder as? NSView, view.window === window {
            window.makeFirstResponder(view)
            host.responder = nil
        }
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
        let keychain = Keychain(service: TestMode.current.service)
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
    @Environment(AIModel.self) private var ai
    @Environment(\.openWindow) private var openWindow
    @Binding var openID: String?
    @State private var shelf = Shelf.all
    @State private var openAt: Int?
    @State private var fullScreen = false
    @State private var overlays = Overlays()
    @State private var router = BackRouter()
    @State private var host = WindowHost()
    @State private var token = UUID()
    @State private var importer = PDFImporter()

    var body: some View {
        ZStack {
            Group {
                if let note = model.notes.first(where: { $0.id == openID }) {
                    NoteScreen(note: note, startAt: openAt, openRecordNote: { target in
                        if target.id != note.id { DriveOnlyFlow(model: model, overlays: overlays).withContent(target) { open($0) } }
                    }) { model.markOpened(note); openID = nil }
                        .id(note.id)
                } else if importer.job?.shown == true {
                    PDFImportScreen(importer: importer) { open($0) }
                } else {
                    LibraryScreen(shelf: $shelf, open: { note, position in
                        DriveOnlyFlow(model: model, overlays: overlays).withContent(note) { open($0, at: position) }
                    }, importer: importer)
                }
            }
            .disabled(overlays.blocksScreen)
            .accessibilityHidden(overlays.blocksScreen)
            if overlays.settings != nil {
                GeometryReader { SettingsCard(window: $0.size) }
                    .disabled(overlays.dialog != nil)
                    .transition(.opacity)
            }
            OverlayLayer()
        }
        .coordinateSpace(name: "root")
        .environment(overlays)
        .environment(\.backRouter, router)
        .environment(\.panelWindow, token)
        .navigationTitle(model.notes.first { $0.id == openID }?.name ?? "Penbrim")
        .background(WindowReader { window in
            host.window = window
            router.window = window
            if window.isKeyWindow || MainWindows.shared.front == nil { MainWindows.shared.makeFront(token) }
            DispatchQueue.main.async { if !(window.firstResponder is NSText) { window.makeFirstResponder(nil) } }
        })
        .onAppear {
            router.overlays = overlays
            router.install()
            let shown = $openID
            importer.showLibrary = { shown.wrappedValue = nil }
            MainWindows.shared.register(token, host)
            ai.windowOpened(token)
            takeSettingsRequest()
            if let id = openID {
                if let note = model.notes.first(where: { $0.id == id }), !note.driveOnly { model.markOpened(note) }
                else if !model.notes.isEmpty { openID = nil }
            }
            model.openNotes[token] = openID
        }
        .onDisappear {
            model.openNotes[token] = nil
            if let window = host.window { MainWindows.shared.setCovered(false, in: window) }
            MainWindows.shared.close(token)
            ai.windowClosed(token)
            if let id = openID {
                let model = model, ai = ai
                DispatchQueue.main.async { try? Self.discardIfUntouched(id, model: model, ai: ai) }
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.didBecomeKeyNotification)) { note in
            if let window = note.object as? NSWindow, window === host.window { MainWindows.shared.makeFront(token) }
        }
        .ignoresSafeArea(.container, edges: .top)
        .background(Pal.bg)
        .environment(\.titleInset, fullScreen ? 0 : 28)
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.didEnterFullScreenNotification)) { note in
            if let window = note.object as? NSWindow, window === host.window { fullScreen = true }
        }
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.didExitFullScreenNotification)) { note in
            if let window = note.object as? NSWindow, window === host.window { fullScreen = false }
        }
        .onChange(of: model.message) { _, message in
            if let message, front { overlays.notify(message, action: uiText("range.close"), sticky: true) { model.message = nil } }
        }
        .onChange(of: model.toast) { _, toast in
            if let toast, front { overlays.notify(toast); model.toast = nil }
        }
        .onChange(of: openID) { old, id in
            model.openNotes[token] = id
            if id == nil { openAt = nil }
            if let old, old != id { DispatchQueue.main.async { left(old) } }
        }
        .onChange(of: MainWindows.shared.settingsRequest) { _, _ in takeSettingsRequest() }
        .onChange(of: overlays.covers) { _, on in coverShown(on) }
        .onChange(of: model.backup) { _, state in announce(state) }
        .onAppear { DispatchQueue.main.async { announce(model.backup) } }
        .onReceive(NotificationCenter.default.publisher(for: .penLensAskPassphrase)) { _ in
            guard front else { return }
            host.window?.makeKeyAndOrderFront(nil)
            askPassphrase()
        }
        .onChange(of: model.notes.map(\.id)) { _, ids in
            if let openID, !ids.contains(openID) { self.openID = nil }
        }
        .onChange(of: model.folders) { _, folders in
            while Shelf.isFolder(shelf) && !folders.contains(shelf) { shelf = Shelf.up(shelf) }
        }
    }

    private func takeSettingsRequest() {
        guard let request = MainWindows.shared.settingsRequest, request.window == token || request.window == nil else { return }
        MainWindows.shared.settingsRequest = nil
        overlays.openSettings()
    }

    private func coverShown(_ on: Bool) {
        guard let window = host.window else { return }
        MainWindows.shared.setCovered(on, in: window)
        CoverFocus.change(on, blocks: overlays.blocksScreen, window: window, host: host)
    }

    private func left(_ id: String) {
        do { try Self.discardIfUntouched(id, model: model, ai: ai) } catch {
            overlays.notify(uiText("app.cannot_remove_the_empty_note_delete_it_from_the"))
        }
    }

    static func discardIfUntouched(_ id: String, model: AppModel, ai: AIModel) throws {
        guard let fresh = model.freshNotes[id], !model.openNotes.values.contains(id) else { return }
        model.freshNotes[id] = nil
        let space = ai.conversations.read(id)
        guard space.memories.isEmpty, space.conversations.allSatisfy({ $0.turns.isEmpty }) else { return }
        try model.discardFresh(id, fresh)
    }

    private func open(_ note: LocalNote, at position: Int? = nil) {
        if model.openNotes.contains(where: { $0.key != token && $0.value == note.id }) {
            openWindow(id: "main", value: note.id)
            return
        }
        model.markOpened(note)
        openAt = position
        openID = note.id
    }

    private var front: Bool { MainWindows.shared.isFront(token) }

    private func announce(_ state: BackupState) {
        guard front else { return }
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
            icon: "ic_lock",
            content: AnyView(PassphraseField(form: form) { unlock(form) }),
            buttons: [DialogButton(label: uiText("c.cancel"), role: .cancel) {},
                      DialogButton(label: uiText("app.ok"), role: .primary, keepOpen: true) { unlock(form) }]))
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
