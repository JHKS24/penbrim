import AVFoundation
import PenLensSync
import SwiftUI

enum PlayClock {
    static func text(_ seconds: TimeInterval) -> String {
        let total = Int(max(0, seconds).rounded(.down))
        return total >= 3600 ? String(format: "%d:%02d:%02d", total / 3600, total / 60 % 60, total % 60)
                             : String(format: "%d:%02d", total / 60, total % 60)
    }
}

struct RecordingCard: View {
    let note: LocalNote
    let content: NoteContent
    @Bindable var audio: RecordingPlayer
    let slot: Int?
    let page: Int
    let openMedia: () -> Void
    let close: () -> Void
    @State private var items: [RecordingItem] = []
    @State private var lengths: [URL: TimeInterval] = [:]
    @State private var chosen: URL?
    @State private var ticks: [Double] = []
    @State private var firstHere: Int64?

    private var playingChosen: Bool { chosen != nil && audio.playing == chosen }

    var body: some View {
        PopCard(title: items.first { $0.url == chosen }?.interfaceName ?? uiText("녹음"), width: 540, done: close) {
            VStack(alignment: .leading, spacing: 14) {
                if items.isEmpty {
                    Text(uiText("이 노트에 녹음이 없어요. 태블릿에서 녹음하면 여기서 들을 수 있어요."))
                        .font(.system(size: 14)).foregroundStyle(Pal.muted).fixedSize(horizontal: false, vertical: true)
                } else {
                    if playingChosen, let firstHere {
                        let seconds = Int(firstHere / 1000)
                        Text(uiText("%@쪽에서 적은 것은 %@분 %@초부터예요.", "\(page)", "\(seconds / 60)", String(format: "%02d", seconds % 60)))
                            .font(.system(size: 14)).foregroundStyle(Pal.muted)
                    }
                    if items.count > 1 { list }
                    bar
                }
                HStack {
                    Spacer(minLength: 0)
                    ActionButton(label: uiText("녹음과 첨부 열기"), icon: "ic_paperclip", kind: .normal, height: 32, action: openMedia)
                }
            }
        }
        .onAppear {
            items = note.recordingItems()
            chosen = audio.playing ?? items.first?.url
        }
        .task(id: items.map(\.url)) {
            let urls = items.map(\.url)
            guard !urls.isEmpty else { return }
            let read = await Task.detached(priority: .utility) {
                Dictionary(uniqueKeysWithValues: urls.map { ($0, (try? AVAudioPlayer(contentsOf: $0))?.duration ?? 0) })
            }.value
            if !Task.isCancelled { lengths = read }
        }
        .task(id: "\(audio.playing?.path ?? "")/\(Int(audio.duration * 1000))/\(slot ?? -1)") {
            guard let url = audio.playing, url == chosen,
                  let replay = InkReplay.of(recordingName: url.lastPathComponent, durationMillis: Int64((audio.duration * 1000).rounded())) else {
                ticks = []; firstHere = nil; return
            }
            let content = content, slot = slot
            let found = await Task.detached(priority: .utility) { () -> ([Double], Int64?) in
                let marks = content.recorded(during: replay).map { (at: $0.at, slot: $0.slot) }
                return (RecordingTicks.ticks(marks, replay: replay), slot.flatMap { RecordingTicks.firstWritten(on: $0, marks, replay: replay) })
            }.value
            if !Task.isCancelled { (ticks, firstHere) = found }
        }
    }

    private var list: some View {
        VStack(spacing: 0) {
            ForEach(items) { item in
                let on = audio.playing == item.url
                Button { chosen = item.url; audio.toggle(item.url) } label: {
                    HStack(spacing: 10) {
                        Icon(name: on && audio.running ? "ic_pause" : "ic_play", size: 16, tint: on ? Pal.brim : Pal.ink)
                        Text(item.interfaceName).font(.system(size: 14, weight: .medium)).foregroundStyle(Pal.ink).lineLimit(1)
                        Text(item.interfaceDate).font(.system(size: 12)).foregroundStyle(Pal.muted).lineLimit(1)
                        Spacer(minLength: 8)
                        if let length = lengths[item.url], length > 0 {
                            Text(PlayClock.text(length)).font(.system(size: 12)).foregroundStyle(Pal.muted).monospacedDigit()
                        }
                    }
                    .padding(.horizontal, 10).frame(height: 36).contentShape(Rectangle())
                }
                .buttonStyle(RowStyle(radius: 8))
            }
        }
    }

    private var bar: some View {
        let duration = playingChosen ? audio.duration : (chosen.flatMap { lengths[$0] } ?? 0)
        let position = playingChosen ? audio.position : 0
        return HStack(spacing: 12) {
            IconButton(icon: playingChosen && audio.running ? "ic_pause" : "ic_play",
                       help: playingChosen && audio.running ? uiText("note.pause") : uiText("note.play"), box: 30, size: 16) {
                guard let chosen else { return }
                if playingChosen { audio.pauseOrResume() } else { audio.play(chosen) }
            }
            Text(PlayClock.text(position)).font(.system(size: 12, weight: .semibold)).foregroundStyle(Pal.brim).monospacedDigit()
            Track(fraction: duration > 0 ? position / duration : 0, ticks: playingChosen ? ticks : []) { at in
                guard let chosen else { return }
                if !playingChosen { audio.play(chosen) }
                audio.seek(to: at * audio.duration, play: false)
            }
            .frame(height: 20)
            .accessibilityLabel(uiText("note.recording_playback_position"))
            Text(PlayClock.text(duration)).font(.system(size: 12)).foregroundStyle(Pal.muted).monospacedDigit()
            Button { audio.follows.toggle() } label: {
                Text(uiText("필기 따라가기")).font(.system(size: 13, weight: .medium)).foregroundStyle(audio.follows ? Pal.brim : Pal.ink)
                    .padding(.horizontal, 12).frame(height: 32)
                    .background(RoundedRectangle(cornerRadius: 8).fill(audio.follows ? Pal.active : Pal.neutral))
                    .contentShape(RoundedRectangle(cornerRadius: 8))
            }
            .buttonStyle(PressStyle(radius: 8))
            .help(uiText("재생하는 필기가 있는 쪽으로 저절로 넘겨요"))
            .accessibilityAddTraits(audio.follows ? .isSelected : [])
        }
        .padding(.leading, 8).padding(.trailing, 7)
        .frame(height: 46)
        .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(Pal.border, lineWidth: 1))
    }
}

private struct Track: View {
    let fraction: Double
    let ticks: [Double]
    let seek: (Double) -> Void

    var body: some View {
        GeometryReader { g in
            let w = g.size.width, mid = g.size.height / 2
            ZStack(alignment: .leading) {
                RoundedRectangle(cornerRadius: 2).fill(Pal.border).frame(height: 3).position(x: w / 2, y: mid)
                RoundedRectangle(cornerRadius: 2).fill(Pal.accent).frame(width: max(0, min(1, fraction)) * w, height: 3)
                    .position(x: max(0, min(1, fraction)) * w / 2, y: mid)
                ForEach(Array(ticks.enumerated()), id: \.offset) { _, t in
                    RoundedRectangle(cornerRadius: 1).fill(Pal.brim).frame(width: 2, height: 10).position(x: t * w, y: mid)
                }
            }
            .contentShape(Rectangle())
            .gesture(DragGesture(minimumDistance: 0).onEnded { seek(min(max($0.location.x / max(w, 1), 0), 1)) })
        }
    }
}
