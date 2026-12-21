import AppKit
import PenLensSync
import SwiftUI

struct RecordingRow: View {
    let note: LocalNote
    let item: RecordingItem
    let desk: TranscriptionDesk?
    let audio: RecordingPlayer
    let play: (URL) -> Void
    @Binding var open: String?

    var body: some View {
        if let desk { Watching(desk: desk) { row($0) } } else { row(nil) }
    }

    private func row(_ desk: TranscriptionDesk?) -> some View {
        let work = "\(note.id)/\(item.id)"
        let running = desk?.current?.id == work
        let waiting = desk?.queue.contains { $0.id == work } == true
        let text = transcript(desk)
        let playing = audio.playing == item.url
        return VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 12) {
                Button { if playing { audio.stop() } else { play(item.url) } } label: {
                    Icon(name: playing ? "ic_square" : "ic_mic", size: 22, tint: Pal.ink).frame(width: 36, height: 36)
                }
                .buttonStyle(RowStyle(radius: 18))
                .help(playing ? uiText("recording.stop") : uiText("note.play"))
                VStack(alignment: .leading, spacing: 3) {
                    Text(item.interfaceName).font(.pen(17)).foregroundStyle(Pal.ink).lineLimit(1)
                    Text(detail(playing: playing, running: running, waiting: waiting, progress: desk?.progress ?? 0))
                        .font(.pen(13)).foregroundStyle(Pal.muted).lineLimit(1)
                }
                Spacer(minLength: 8)
                if text != nil {
                    Button(open == item.id ? uiText("recording.hide_transcript") : uiText("recording.show_transcript")) { open = open == item.id ? nil : item.id }
                        .controlSize(.small)
                }
                if let desk, !running, !waiting {
                    Menu(text == nil ? uiText("recording.transcribe") : uiText("recording.transcribe_again")) {
                        Button(uiText("recording.transcribe_in_korean")) { desk.transcribe(note: note, recording: item, locale: Locale(identifier: "ko-KR")) }
                        Button(uiText("recording.transcribe_in_english")) { desk.transcribe(note: note, recording: item, locale: Locale(identifier: "en-US")) }
                    }
                    .menuStyle(.borderlessButton).fixedSize().controlSize(.small)
                    .help(uiText("recording.transcribe_on_this_mac_and_add_the_text_to"))
                }
                if running { Button(uiText("recording.stop.recording")) { desk?.cancel() }.controlSize(.small) }
                Button(uiText("recording.export")) { export() }.controlSize(.small).help(uiText("recording.save_audio_file"))
            }
            .padding(.horizontal, 24).padding(.vertical, 10)
            .frame(minHeight: 52)
            if open == item.id, let text { TranscriptBox(text: text).padding(.horizontal, 24).padding(.bottom, 12) }
        }
    }

    private func detail(playing: Bool, running: Bool, waiting: Bool, progress: Double) -> String {
        if running { return uiText("recording.transcribing_on_this_mac", "\(Int((progress * 100).rounded()))") }
        if waiting { return uiText("recording.waiting_to_transcribe") }
        let length = MediaList.duration(item.url)
        return [item.interfaceDate, playing ? uiText("recording.playing_in_note") : length].filter { !$0.isEmpty }.joined(separator: ", ")
    }

    private func transcript(_ desk: TranscriptionDesk?) -> String? {
        if let link = item.transcripts.max(by: { $0.at < $1.at }), let url = note.attachmentURL(link.attachment),
           let text = try? String(contentsOf: url, encoding: .utf8) { return text }
        return desk?.transcript(noteID: note.id, recording: item)?.text()
    }

    private func export() {
        let panel = NSSavePanel()
        let stamp = DateFormatter()
        stamp.locale = Locale(identifier: "ko_KR")
        stamp.dateFormat = "yyyy-MM-dd HH-mm"
        let name = item.name.map { "/:\\".contains($0) ? "-" : $0 }
        panel.nameFieldStringValue = "\(String(name)) \(stamp.string(from: item.startedAt)).m4a"
        panel.allowedContentTypes = [.mpeg4Audio]
        guard panel.runModal() == .OK, let target = panel.url else { return }
        ErrorLog.attempt("recording.save") { try FileManager.default.removeItem(at: target) }
        ErrorLog.attempt("recording.save") { try FileManager.default.copyItem(at: item.url, to: target) }
    }
}

private struct Watching<Content: View>: View {
    @ObservedObject var desk: TranscriptionDesk
    let content: (TranscriptionDesk) -> Content
    var body: some View { content(desk) }
}

struct TranscriptBox: View {
    let text: String
    @State private var copied = false

    var body: some View {
        VStack(alignment: .trailing, spacing: 6) {
            ScrollView {
                Text(text).font(.pen(14)).foregroundStyle(Pal.ink).textSelection(.enabled)
                    .frame(maxWidth: .infinity, alignment: .leading).padding(12)
            }
            .frame(maxHeight: 240)
            .background(RoundedRectangle(cornerRadius: 10).fill(Pal.neutral))
            Button(copied ? uiText("recording.copied") : uiText("chat.copy")) {
                NSPasteboard.general.clearContents()
                NSPasteboard.general.setString(text, forType: .string)
                copied = true
            }
            .controlSize(.small)
        }
    }
}

struct DeskState: View {
    @ObservedObject var desk: TranscriptionDesk

    var body: some View {
        if desk.current != nil {
            HStack(spacing: 8) {
                ProgressView(value: desk.progress).frame(width: 120)
                Text(uiText("recording.transcribing", "\(Int((desk.progress * 100).rounded()))") + (desk.queue.isEmpty ? "" : uiText("recording.recordings_queued", Int64(desk.queue.count))))
                    .font(.caption).foregroundStyle(.secondary)
            }
        }
        if let error = desk.lastError {
            Text(uiMessage(error)).font(.caption).foregroundStyle(Pal.danger).fixedSize(horizontal: false, vertical: true)
        }
    }
}

extension RecordingItem {
    var interfaceDate: String {
        let locale = InterfaceLanguage.shared.locale
        if Calendar.current.isDate(startedAt, equalTo: Date(), toGranularity: .year) {
            return startedAt.formatted(.dateTime.month().day().hour().minute().locale(locale))
        }
        return startedAt.formatted(.dateTime.year().month().day().hour().minute().locale(locale))
    }
    var interfaceName: String { title ?? uiText("recording.number", "\(number)") }
}
