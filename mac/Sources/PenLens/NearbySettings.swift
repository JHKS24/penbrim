import AppKit
import PenLensSync
import SwiftUI

struct NearbySettings: View {
    @Environment(AppModel.self) private var model
    @ObservedObject var receiver: NearbyLink
    @State private var slide = 0
    @State private var showCode = false
    @State private var confirmShare = false
    @State private var confirmReset = false
    @State private var message: String?

    var body: some View {
        SetGroup {
            if !model.nearbyOn {
                VStack(alignment: .leading, spacing: 10) {
                    HStack {
                        Text(slide == 0 ? uiText("nearby_title") : slide == 1 ? uiText("nearby_travel") : uiText("nearby_cloud"))
                            .font(.system(size: 15, weight: .semibold))
                        Spacer()
                        ForEach(0..<3, id: \.self) { index in
                            Circle().fill(index == slide ? Pal.brim : Pal.border).frame(width: 6, height: 6)
                        }
                    }
                    Text(slide == 0 ? uiText("nearby_mac_intro") : slide == 1 ? uiText("nearby_travel_d") : uiText("nearby_cloud_d"))
                        .font(.system(size: 13)).foregroundStyle(Pal.muted).fixedSize(horizontal: false, vertical: true)
                    HStack {
                        if slide > 0 { SetButton(label: uiText("nearby_previous")) { slide -= 1 } }
                        SetButton(label: slide == 2 ? uiText("nearby_start") : uiText("nearby_next")) { slide = (slide + 1) % 3 }
                        Spacer()
                        SetButton(label: uiText("nearby_pair"), style: .primary) {
                            showCode = true
                            model.setNearby(true)
                        }
                    }
                }.padding(16)
            } else {
                SetSwitchRow(title: uiText("nearby_pair"), desc: uiText("nearby_mac_on"), isOn: Binding(
                    get: { model.nearbyOn }, set: { enabled in model.setNearby(enabled) }))
                SetHairline()
                if receiver.busy { ProgressView().controlSize(.small).padding() }
                else if receiver.failed {
                    SetRow(title: uiText("nearby_only")) {
                        SetButton(label: uiText("nearby_reset")) { Task { await receiver.start() } }
                    }
                } else if let code = receiver.code {
                    SetRow(title: receiver.lastContact.map { uiText("nearby_last") + "  " + $0.formatted(date: .omitted, time: .shortened) } ?? uiText("nearby_wait")) {
                        SetButton(label: showCode ? uiText("nearby_hide") : uiText("nearby_show")) { showCode.toggle() }
                    }
                    if showCode {
                        HStack(spacing: 18) {
                            if let image = TabletSpeechSettings.qr(code) {
                                Image(nsImage: image).interpolation(.none).resizable().frame(width: 176, height: 176)
                                    .padding(12).background(.white, in: RoundedRectangle(cornerRadius: 12))
                                    .accessibilityLabel(uiText("speech.tablet.qr"))
                            }
                            VStack(alignment: .leading, spacing: 12) {
                                Text(uiText("nearby_show_d")).font(.system(size: 12)).foregroundStyle(Pal.muted)
                                    .fixedSize(horizontal: false, vertical: true)
                                SetButton(label: uiText("speech.tablet.copy")) {
                                    NSPasteboard.general.clearContents()
                                    NSPasteboard.general.setData(Data(), forType: .init("org.nspasteboard.ConcealedType"))
                                    NSPasteboard.general.setString(code, forType: .string)
                                    message = uiText("speech.tablet.copied")
                                }
                                Button(uiText("nearby_rekey")) { confirmReset = true }.buttonStyle(.link)
                            }
                        }.padding(.horizontal, 16).padding(.bottom, 12)
                    }
                    SetHairline()
                    SetRow(title: uiText("nearby_ai"), desc: uiText("nearby_ai_d"),
                           tag: (receiver.sharing ? uiText("nearby_allowed") : uiText("nearby_off"), receiver.sharing ? .ok : .neutral)) {
                        SetButton(label: receiver.sharing ? uiText("nearby_stop") : uiText("nearby_allow")) {
                            if receiver.sharing { setShare(false) } else { confirmShare = true }
                        }
                    }
                }
                if let message { SetFootnote(text: message) }
            }
        }
        .confirmationDialog(uiText("nearby_ai_ask"), isPresented: $confirmShare, titleVisibility: .visible) {
            Button(uiText("nearby_allow")) { setShare(true) }
            Button(uiText("취소"), role: .cancel) {}
        } message: { Text(uiText("nearby_ai_what")) }
        .confirmationDialog(uiText("nearby_reset_question"), isPresented: $confirmReset, titleVisibility: .visible) {
            Button(uiText("nearby_rekey"), role: .destructive) {
                message = nil
                Task { await receiver.start(reset: true) }
            }
            Button(uiText("취소"), role: .cancel) {}
        } message: { Text(uiText("nearby_reset_d")) }

        SetGroup {
            SetRow(title: uiText("nearby_backup"), desc: model.backupFolder?.lastPathComponent ?? uiText("nearby_backup_d")) {
                SetButton(label: uiText("nearby_pick")) {
                    let picker = NSOpenPanel()
                    picker.canChooseDirectories = true
                    picker.canChooseFiles = false
                    picker.canCreateDirectories = true
                    picker.message = uiText("nearby_backup_d")
                    if picker.runModal() == .OK, let folder = picker.url { model.setBackupFolder(folder) }
                }
            }
            SetHairline()
            SetRow(title: uiText("nearby_restore"), desc: uiText("nearby_restore_d")) {
                SetButton(label: uiText("nearby_restore_action")) {
                    let picker = NSOpenPanel()
                    picker.canChooseDirectories = true
                    picker.canChooseFiles = false
                    picker.message = uiText("nearby_restore_d")
                    picker.prompt = uiText("nearby_restore_action")
                    if picker.runModal() == .OK, let folder = picker.url {
                        Task { await model.restoreNearby(folder) }
                    }
                }
                .disabled(model.backingUp)
            }
            if model.backingUp { ProgressView().controlSize(.small).padding(.horizontal, 16) }
            if model.backupFolder == nil, let line = model.backupLine { SetFootnote(text: line) }
            if model.backupFolder != nil {
                SetHairline()
                SetRow(title: model.backupLine ?? uiText("nearby_backup_hint")) {
                    SetButton(label: uiText("nearby_backup_now")) { Task { await model.refresh(); await model.backUpNearby() } }
                    SetButton(label: uiText("nearby_backup_stop")) { model.setBackupFolder(nil) }
                }
            }
        }
    }

    private func setShare(_ enabled: Bool) {
        do { try receiver.share(enabled); message = nil }
        catch { message = uiError(error) }
    }
}
