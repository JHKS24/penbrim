import AppKit
import PenLensSync
import SwiftUI
import UniformTypeIdentifiers

struct TutorSettings: View {
    @Environment(AIModel.self) private var ai
    @State private var on = TutorChoices.on
    @State private var choice = TutorChoices.choice
    @State private var point = TutorChoices.pointChoice
    @State private var picture = TutorChoices.picture
    @State private var catalogs: [String: [AIModelRow]] = [:]
    @State private var pointer = false
    @State private var style = PointerStyle.load()

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            SetHead(title: uiText("과외 선생"),
                    sub: uiText("노트 화면 왼쪽 아래 [과외]로 지금 쪽을 물으면, 가리키개가 글자 줄, 손글씨 줄, 그림 칸을 차례로 가리키며 설명해요. 다음 단계는 직접 넘기거나 자동으로 넘겨요."))
            SetGroup {
                SetSwitchRow(title: uiText("과외 선생 켜기"),
                             desc: on ? uiText("[과외]에서 물을 때마다 노트의 AI 대화에 한 차례로 이어서, 지금 쪽의 그림과 글자 줄, 손글씨 줄 위치를 이 모델에 보내요. 기록을 남길지는 노트마다 정하고, 남기면 AI 창 대화에도 남아요.")
                                      : uiText("꺼져 있어요. 켜면 노트 화면에 [과외] 버튼이 생겨요."),
                             isOn: Binding(get: { on }, set: { on = $0; TutorChoices.on = $0 }))
                if on {
                    SetHairline()
                    SetRow(title: uiText("과외 모델"), desc: uiText("풀이를 보고 짚어 주는 일이라 사진을 보는 좋은 모델이 맞아요.")) {
                        picker(selection: choice, none: uiText("대화와 같게"), pictures: false) { choice = $0; TutorChoices.choice = $0 }
                    }
                    SetHairline()
                    SetRow(title: uiText("위치 보조 모델"),
                           desc: uiText("그림이나 그래프를 짚을 때 그림을 보는 값싼 모델이 칸 대신 정확한 자리를 찾아요(gpt-6-luna 같은 모델).")) {
                        picker(selection: point, none: uiText("쓰지 않음"), pictures: true) { point = $0; TutorChoices.pointChoice = $0 }
                    }
                    SetHairline()
                    SetRow(title: uiText("그림 선호"), desc: uiText("과외 선생이 설명에 그림이나 도표를 얼마나 그릴지 정해요.")) {
                        Picker(uiText("그림 선호"), selection: Binding(get: { picture ?? "" }, set: { v in
                            picture = v.isEmpty ? nil : v; TutorChoices.picture = picture
                        })) {
                            Text(TutorChoices.pictureName(nil)).tag("")
                            ForEach(TutorChoices.pictures, id: \.self) { Text(TutorChoices.pictureName($0)).tag($0) }
                        }
                        .labelsHidden().pickerStyle(.menu).fixedSize()
                    }
                    SetHairline()
                    SetRow(title: uiText("가리키는 모양"), desc: uiText("쪽을 짚는 가리키개의 모양, 색, 크기예요.")) {
                        HStack(spacing: 10) {
                            PointerPreview(style: style, color: TutorColors.step(0)).frame(width: 44, height: 44)
                            SetButton(label: uiText("바꾸기")) { pointer = true }
                        }
                    }
                }
            }
        }
        .sheet(isPresented: $pointer) { PointerSheet(done: { pointer = false; style = PointerStyle.load() }) }
        .task(id: on) {
            guard on else { return }
            for p in ai.providers where ai.ready(p) && catalogs[p] == nil {
                catalogs[p] = await ai.catalog(p, refresh: false).models
            }
        }
    }

    private func picker(selection: ChatSuggestChoice?, none: String, pictures: Bool, set: @escaping (ChatSuggestChoice?) -> Void) -> some View {
        let current = selection.map { $0.provider + "|" + $0.model } ?? ""
        let listed = ai.providers.filter { ai.ready($0) && !(catalogs[$0] ?? []).isEmpty }
        return Picker("", selection: Binding(get: { current }, set: { picked in
            guard picked != current else { return }
            let parts = picked.split(separator: "|", maxSplits: 1).map(String.init)
            set(parts.count == 2 ? ChatSuggestChoice(provider: parts[0], model: parts[1]) : nil)
        })) {
            Text(none).tag("")
            if let selection, !listed.contains(where: { p in p == selection.provider && (catalogs[p] ?? []).contains { $0.id == selection.model } }) {
                Text(ai.suggestLabel(selection)).tag(current)
            }
            ForEach(listed, id: \.self) { p in
                Section(ai.shortName(p)) {
                    ForEach((catalogs[p] ?? []).filter { !pictures || $0.imageInput != false }) { entry in
                        Text(entry.label + (entry.imageInput == false ? uiText("  (이미지 안 받음)") : "")).tag(p + "|" + entry.id)
                    }
                }
            }
        }
        .labelsHidden().pickerStyle(.menu).fixedSize()
    }
}

struct PointerSheet: View {
    let done: () -> Void
    @State private var style = PointerStyle.load()
    @State private var spot = false
    @State private var own = Color.red
    private static let quick: [UInt32] = [0xFFE5_484D, 0xFFF0_8C00, 0xFF2F_9E44, 0xFF1C_7ED6, 0xFF70_48E8, 0xFF1F_2328]

    private func name(_ shape: PointerStyle.Shape) -> String {
        switch shape {
        case .finger: uiText("손가락")
        case .arrow: uiText("화살표")
        case .stick: uiText("지시봉")
        case .laser: uiText("레이저")
        case .ring: uiText("고리")
        case .image: uiText("내 그림")
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(uiText("가리키는 모양")).font(.pen(17, true)).foregroundStyle(Pal.ink)
            ZStack {
                RoundedRectangle(cornerRadius: 12).fill(Pal.neutral)
                VStack(alignment: .leading, spacing: 6) {
                    ForEach(0..<3, id: \.self) { _ in Capsule().fill(Pal.ink.opacity(0.12)).frame(height: 8) }
                }.padding(.horizontal, 40)
                PointerPreview(style: style, color: TutorColors.step(0)).frame(width: 120, height: 100)
            }
            .frame(height: 120)
            Text(uiText("모양")).font(.pen(13, true)).foregroundStyle(Pal.muted)
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: 3), spacing: 8) {
                ForEach(PointerStyle.Shape.allCases, id: \.self) { shape in
                    let chosen = style.shape == shape
                    Button {
                        if shape == .image { pickPicture() } else { style.shape = shape }
                    } label: {
                        VStack(spacing: 2) {
                            if shape == .image && !FileManager.default.fileExists(atPath: PointerStyle.imageURL.path) {
                                Icon(name: "ic_image", size: 24, tint: Pal.muted).frame(height: 48)
                            } else {
                                PointerPreview(style: PointerStyle(shape: shape, color: style.color, size: 0.9, hotX: style.hotX, hotY: style.hotY),
                                               color: TutorColors.step(0)).frame(width: 64, height: 48)
                            }
                            Text(name(shape)).font(.pen(12, chosen)).foregroundStyle(chosen ? Pal.accent : Pal.muted)
                        }
                        .frame(maxWidth: .infinity).padding(.vertical, 6)
                        .background(RoundedRectangle(cornerRadius: 10).fill(chosen ? Pal.active : Pal.paper))
                        .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(chosen ? Pal.accent : Pal.border, lineWidth: chosen ? 2 : 1))
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(PressStyle(radius: 10))
                }
            }
            if style.shape == .image {
                PenButton(label: uiText("끝 자리 다시 고르기"), style: .outline, size: 13, height: 32) { spot = true }
            }
            Text(uiText("색")).font(.pen(13, true)).foregroundStyle(Pal.muted)
            HStack(spacing: 8) {
                colorDot(0, fill: AnyShapeStyle(AngularGradient(colors: (0..<6).map { Color(nsColor: TutorColors.step($0)) } + [Color(nsColor: TutorColors.step(0))], center: .center)),
                         help: uiText("단계 색"))
                ForEach(Self.quick, id: \.self) { c in colorDot(c, fill: AnyShapeStyle(Color(nsColor: NSColor(ink: c))), help: uiText("고른 색")) }
                ColorPicker("", selection: Binding(get: { style.color == 0 || Self.quick.contains(style.color) ? own : Color(nsColor: NSColor(ink: style.color)) },
                                                   set: { c in own = c; style.color = Self.argb(c) }), supportsOpacity: false)
                    .labelsHidden().help(uiText("다른 색 고르기"))
            }
            Text(uiText("크기")).font(.pen(13, true)).foregroundStyle(Pal.muted)
            Slider(value: Binding(get: { Double(style.size) }, set: { style.size = CGFloat($0) }),
                   in: Double(PointerStyle.minSize)...Double(PointerStyle.maxSize))
            HStack {
                Spacer()
                PenButton(label: uiText("취소"), style: .outline, size: 14, height: 36) { done() }
                PenButton(label: uiText("완료"), style: .primary, size: 14, height: 36) { style.save(); done() }
            }
        }
        .padding(20)
        .frame(width: 400)
        .sheet(isPresented: $spot) { SpotPicker(x: style.hotX, y: style.hotY) { x, y in style.hotX = x; style.hotY = y; spot = false } cancel: { spot = false } }
    }

    private func colorDot(_ value: UInt32, fill: AnyShapeStyle, help: String) -> some View {
        let chosen = style.color == value
        return Button { style.color = value } label: {
            Circle().fill(fill).frame(width: 24, height: 24)
                .overlay(Circle().strokeBorder(chosen ? Pal.accent : Pal.border, lineWidth: chosen ? 2.5 : 1).padding(chosen ? -3 : 0))
                .frame(width: 30, height: 30).contentShape(Circle())
        }
        .buttonStyle(.plain).help(help)
    }

    private static func argb(_ c: Color) -> UInt32 {
        let n = NSColor(c).usingColorSpace(.sRGB) ?? .red
        func byte(_ v: CGFloat) -> UInt32 { UInt32(max(0, min(255, (v * 255).rounded()))) }
        return 0xFF00_0000 | byte(n.redComponent) << 16 | byte(n.greenComponent) << 8 | byte(n.blueComponent)
    }

    private func pickPicture() {
        let panel = NSOpenPanel()
        panel.allowedContentTypes = [.image]
        panel.allowsMultipleSelection = false
        guard panel.runModal() == .OK, let url = panel.url else { return }
        guard PointerStyle.keepImage(from: url) else { return }
        style.shape = .image
        spot = true
    }
}

private struct SpotPicker: View {
    @State var x: CGFloat
    @State var y: CGFloat
    let done: (CGFloat, CGFloat) -> Void
    let cancel: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(uiText("그림에서 끝이 될 곳을 누르세요.")).font(.pen(14, false)).foregroundStyle(Pal.muted)
            if let image = NSImage(contentsOf: PointerStyle.imageURL) {
                GeometryReader { g in
                    let scale = min(g.size.width / max(1, image.size.width), g.size.height / max(1, image.size.height))
                    let w = image.size.width * scale, h = image.size.height * scale
                    let box = CGRect(x: (g.size.width - w) / 2, y: (g.size.height - h) / 2, width: w, height: h)
                    ZStack(alignment: .topLeading) {
                        Image(nsImage: image).resizable().interpolation(.high).frame(width: w, height: h).offset(x: box.minX, y: box.minY)
                        Canvas { c, _ in
                            let p = CGPoint(x: box.minX + x * w, y: box.minY + y * h)
                            for (width, color) in [(4.0, Color.white), (2.0, Color(nsColor: NSColor(ink: 0xFFD9_363E)))] {
                                var path = Path()
                                path.move(to: CGPoint(x: p.x - 10, y: p.y)); path.addLine(to: CGPoint(x: p.x + 10, y: p.y))
                                path.move(to: CGPoint(x: p.x, y: p.y - 10)); path.addLine(to: CGPoint(x: p.x, y: p.y + 10))
                                c.stroke(path, with: .color(color), lineWidth: width)
                            }
                        }
                    }
                    .contentShape(Rectangle())
                    .gesture(DragGesture(minimumDistance: 0).onChanged { v in
                        x = min(1, max(0, (v.location.x - box.minX) / max(1, w)))
                        y = min(1, max(0, (v.location.y - box.minY) / max(1, h)))
                    })
                }
                .frame(height: 240)
                .background(RoundedRectangle(cornerRadius: 14).fill(Pal.neutral))
            }
            HStack {
                Spacer()
                PenButton(label: uiText("취소"), style: .outline, size: 14, height: 36) { cancel() }
                PenButton(label: uiText("완료"), style: .primary, size: 14, height: 36) { done(x, y) }
            }
        }
        .padding(20).frame(width: 380)
    }
}

@MainActor @Observable
final class LectureListModel {
    var files: [LectureTextFile] = []
    @ObservationIgnored let store: LectureTextStore
    @ObservationIgnored let noteID: String
    @ObservationIgnored var notify: (String) -> Void = { _ in }
    init(store: LectureTextStore, noteID: String) { self.store = store; self.noteID = noteID; reload() }
    func reload() { files = (try? store.list(noteID)) ?? [] }

    func add() {
        let panel = NSOpenPanel()
        panel.allowedContentTypes = [UTType(filenameExtension: "srt"), UTType(filenameExtension: "vtt"), .plainText, .text].compactMap { $0 }
        panel.allowsMultipleSelection = true
        guard panel.runModal() == .OK else { return }
        for url in panel.urls {
            do {
                let size = (try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
                guard size <= 8 * 1024 * 1024 else { notify(uiText("자막 파일이 너무 커요(8MB까지).")); continue }
                let file = try store.add(noteID, name: url.lastPathComponent, bytes: try Data(contentsOf: url))
                notify(file.lines.isEmpty ? uiText("이 파일에서 읽을 글을 찾지 못했어요.") : uiText("%@를 넣었어요(%d줄).", file.name, file.lines.count))
            } catch { notify(error.localizedDescription) }
        }
        reload()
    }

    func remove(_ file: LectureTextFile) {
        do { try store.remove(noteID, id: file.id) } catch { notify(error.localizedDescription) }
        reload()
    }
}

struct LectureList: View {
    @Bindable var model: LectureListModel
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(uiText("교수님 말씀을 받아 적은 SRT, VTT, TXT 파일을 이 노트에 넣어 두면, 과외 선생이 이 쪽에 해당하는 말씀을 찾아 강의 흐름대로 설명해요."))
                .font(.pen(14, false)).foregroundStyle(Pal.muted).fixedSize(horizontal: false, vertical: true)
            if model.files.isEmpty {
                Text(uiText("아직 넣은 자막이 없어요.")).font(.pen(14, false)).foregroundStyle(Pal.quiet).padding(.vertical, 8)
            } else {
                VStack(spacing: 0) {
                    ForEach(model.files, id: \.id) { file in
                        let timed = file.lines.contains { $0.startMs != nil }
                        HStack(spacing: 8) {
                            Icon(name: "ic_captions", size: 20, tint: Pal.muted)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(file.name).font(.pen(14, true)).foregroundStyle(Pal.ink).lineLimit(1).truncationMode(.middle)
                                Text(timed ? uiText("%d줄, 시간 있음", file.lines.count) : uiText("%d문단", file.lines.count))
                                    .font(.pen(12, false)).foregroundStyle(Pal.quiet)
                            }
                            Spacer()
                            IconButton(icon: "ic_trash_2", help: uiText("%@ 빼기", file.name), tint: Pal.muted, box: 32, size: 18) { model.remove(file) }
                        }
                        .padding(.vertical, 6)
                        if file.id != model.files.last?.id { Rectangle().fill(Pal.borderSoft).frame(height: 1) }
                    }
                }
            }
        }
        .padding(.horizontal, 24).padding(.bottom, 12)
    }
}
