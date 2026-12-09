import AppKit
import PenLensSync
import SwiftUI

struct ConnectView: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        VStack(alignment: .leading, spacing: 24) {
            HStack(spacing: 12) {
                Icon(name: "penlens", size: 40, tint: nil)
                Text(verbatim: "Penbrim").font(.pen(26, true)).foregroundStyle(Pal.ink)
            }
            VStack(alignment: .leading, spacing: 8) {
                Text(uiText("settings.open_tablet_notes_on_your_mac")).font(.pen(30, true)).foregroundStyle(Pal.ink)
                Text(uiText("settings.connect_to_the_same_google_drive_account_to_sync"))
                    .font(.pen(15)).foregroundStyle(Pal.muted).lineSpacing(3).fixedSize(horizontal: false, vertical: true)
            }
            VStack(alignment: .leading, spacing: 20) {
                if !model.clientIsBuiltIn {
                    step(1, uiText("settings.google_cloud_client_file"), done: model.client != nil) {
                        Text(uiText("settings.in_the_tablet_app_s_google_cloud_project_create"))
                            .font(.pen(14)).foregroundStyle(Pal.muted).fixedSize(horizontal: false, vertical: true)
                        HStack(spacing: 10) {
                            PenButton(label: model.client == nil ? uiText("settings.choose_file") : uiText("settings.choose_another_file"), style: .outline, action: chooseFile)
                            if let client = model.client {
                                Text(uiText("settings.ready", "\(client.id.prefix(12))")).font(.pen(13)).foregroundStyle(Pal.muted)
                            }
                        }
                    }
                }
                step(model.clientIsBuiltIn ? 1 : 2, uiText("set.connect_google"), done: { if case .connected = model.link { true } else { false } }()) {
                    Text(uiText("settings.sign_in_with_the_same_google_account_as_on"))
                        .font(.pen(14)).foregroundStyle(Pal.muted).fixedSize(horizontal: false, vertical: true)
                    HStack(spacing: 10) {
                        if model.link == .connecting {
                            ProgressView().controlSize(.small)
                            Text(uiText("settings.waiting_for_the_browser")).font(.pen(14)).foregroundStyle(Pal.muted)
                            PenButton(label: uiText("c.cancel"), style: .outline) { model.cancelSignIn() }
                        } else {
                            PenButton(label: uiText("settings.connect_in_browser"), icon: "ic_refresh_cw", style: .primary) { Task { await model.signIn() } }
                                .disabled(model.client == nil)
                                .opacity(model.client == nil ? 0.4 : 1)
                        }
                    }
                }
            }
            .padding(24)
            .background(RoundedRectangle(cornerRadius: 22).fill(Pal.paper))
            .overlay(RoundedRectangle(cornerRadius: 22).strokeBorder(Pal.border, lineWidth: 1))
        }
        .padding(40)
        .frame(maxWidth: 600)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Pal.bg)
    }

    private func step<Body: View>(_ number: Int, _ title: String, done: Bool, @ViewBuilder body: () -> Body) -> some View {
        HStack(alignment: .top, spacing: 14) {
            ZStack {
                Circle().fill(done ? Pal.accent : Pal.active).frame(width: 26, height: 26)
                if done { Icon(name: "ic_check", size: 16, tint: Pal.paper) }
                else { Text("\(number)").font(.pen(14, true)).foregroundStyle(Pal.accent) }
            }
            VStack(alignment: .leading, spacing: 10) {
                Text(title).font(.pen(17, true)).foregroundStyle(Pal.ink)
                body()
            }
        }
    }

    private func chooseFile() {
        let panel = NSOpenPanel()
        panel.allowedContentTypes = [.json]
        panel.message = uiText("settings.choose_the_desktop_oauth_client_json_file_from_google")
        if panel.runModal() == .OK, let url = panel.url { model.useClientFile(url) }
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

