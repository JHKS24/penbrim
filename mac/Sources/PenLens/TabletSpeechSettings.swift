import AppKit
import CoreImage.CIFilterBuiltins
import PenLensSync
import SwiftUI

struct TabletSpeechSettings: View {
    @ObservedObject private var receiver = TabletSpeechReceiver.shared
    @State private var showCode = false
    @State private var installing: String?
    @State private var message: String?
    @State private var reset = false

    var body: some View {
        SetGroup {
            if #available(macOS 26, *) {
                SetSwitchRow(title: uiText("speech.tablet.title"), desc: uiText("speech.tablet.detail"),
                             isOn: Binding(get: { receiver.enabled }, set: { on in
                                 showCode = on
                                 message = nil
                                 if on { Task { await receiver.start() } } else { receiver.stop() }
                             })).disabled(receiver.starting)
                if receiver.failed {
                    SetFootnote(text: uiText("speech.tablet.failed"))
                } else if let code = receiver.code {
                    SetHairline()
                    SetRow(title: receiver.active > 0 ? uiText("speech.tablet.listening") : uiText("speech.tablet.waiting"),
                           desc: String(code.split(separator: "|")[1])) {
                        SetButton(label: showCode ? uiText("speech.tablet.hide") : uiText("speech.tablet.show")) { showCode.toggle() }
                    }
                    if showCode {
                        HStack(spacing: 18) {
                            if let image = Self.qr(code) {
                                Image(nsImage: image).interpolation(.none).resizable().frame(width: 156, height: 156)
                                    .padding(12).background(.white, in: RoundedRectangle(cornerRadius: 12))
                                    .accessibilityLabel(uiText("speech.tablet.qr"))
                            }
                            VStack(alignment: .leading, spacing: 12) {
                                Text(uiText("speech.tablet.instructions")).font(.system(size: 12)).foregroundStyle(Pal.muted)
                                    .fixedSize(horizontal: false, vertical: true)
                                SetButton(label: uiText("speech.tablet.copy")) {
                                    NSPasteboard.general.clearContents()
                                    NSPasteboard.general.setData(Data(), forType: .init("org.nspasteboard.ConcealedType"))
                                    NSPasteboard.general.setString(code, forType: .string)
                                    message = uiText("speech.tablet.copied")
                                }
                                Button(uiText("speech.tablet.reset")) { reset = true }.buttonStyle(.link)
                            }
                        }.padding(.horizontal, 16).padding(.bottom, 14)
                    }
                    ForEach(["ko-KR", "en-US"], id: \.self) { tag in
                        if !receiver.languages.contains(tag) {
                            SetHairline()
                            SetRow(title: tag == "ko-KR" ? uiText("speech.tablet.ko") : uiText("speech.tablet.en")) {
                                SetButton(label: installing == tag ? uiText("speech.tablet.installing") : uiText("speech.tablet.install")) {
                                    installing = tag
                                    message = nil
                                    Task {
                                        defer { installing = nil }
                                        do { try await receiver.installModel(tag) }
                                        catch { message = uiError(error) }
                                    }
                                }.disabled(installing != nil)
                            }
                        }
                    }
                    if let message { SetFootnote(text: message) }
                }
            } else {
                SetRow(title: uiText("speech.tablet.title"), desc: uiText("speech.tablet.requires"))
            }
        }
        .confirmationDialog(uiText("speech.tablet.resetQuestion"), isPresented: $reset, titleVisibility: .visible) {
            Button(uiText("speech.tablet.reset"), role: .destructive) {
                message = nil
                Task { await receiver.start(reset: true) }
            }
            Button(uiText("취소"), role: .cancel) {}
        }
    }

    static func qr(_ code: String) -> NSImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(code.utf8)
        filter.correctionLevel = "M"
        guard let image = filter.outputImage?.transformed(by: CGAffineTransform(scaleX: 6, y: 6)),
              let rendered = CIContext().createCGImage(image, from: image.extent) else { return nil }
        return NSImage(cgImage: rendered, size: .zero)
    }
}
