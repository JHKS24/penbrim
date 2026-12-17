import AppKit
import PenLensSync
import SwiftUI

@MainActor
enum DriveConnect {
    static func start(model: AppModel) {
        guard model.link != .connecting else { return }
        if model.client == nil {
            let panel = NSOpenPanel()
            panel.allowedContentTypes = [.json]
            panel.message = uiText("settings.choose_the_desktop_oauth_client_json_file_from_google")
            guard panel.runModal() == .OK, let url = panel.url else { return }
            model.useClientFile(url)
            guard model.client != nil else { return }
        }
        Task { await model.signIn() }
    }
}

struct InterfaceLanguageSettings: View {
    var body: some View {
        Section {
            @Bindable var language = InterfaceLanguage.shared
            Picker(uiText("language.title"), selection: $language.choice) {
                Text(uiText("language.system")).tag(InterfaceLanguage.Choice.system)
                Text("한국어").tag(InterfaceLanguage.Choice.ko)
                Text("English").tag(InterfaceLanguage.Choice.en)
            }
        }
    }
}
