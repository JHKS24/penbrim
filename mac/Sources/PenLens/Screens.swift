import AppKit
import PenLensSync
import SwiftUI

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
