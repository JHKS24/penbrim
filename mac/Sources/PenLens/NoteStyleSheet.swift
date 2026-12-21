import SwiftUI
import PenLensSync

@MainActor @Observable
final class NoteStyleChoice {
    var template: PaperTemplate
    var size: PaperSize
    var layout: NoteLayout
    var color: UInt32
    var keep = false

    init(template: PaperTemplate, size: PaperSize, layout: NoteLayout, color: UInt32 = NoteStyleDefaults.white) {
        self.template = template; self.size = size; self.layout = layout; self.color = color
    }

    var style: NoteStyle {
        NoteStyle(template: template, size: size, color: color == NoteStyleDefaults.white ? nil : color, layout: layout)
    }
}

enum NoteStyleDefaults {
    static let white: UInt32 = 0xFFFF_FFFF
    static let colors: [UInt32] = [white, 0xFFED_EEF0, 0xFFF7_EEDF, 0xFFF7_E3E3, 0xFFDD_E9EC, 0xFFE3_F0E4, 0xFFFB_F4D5, 0xFFEC_E7F5]

    @MainActor static func choice() -> NoteStyleChoice {
        let d = UserDefaults.standard
        return NoteStyleChoice(
            template: d.string(forKey: "new-note-template").flatMap(PaperTemplate.init(rawValue:)) ?? .PLAIN,
            size: d.string(forKey: "new-note-size").flatMap(PaperSize.init(rawValue:)) ?? .PORTRAIT,
            layout: d.string(forKey: "new-note-layout").flatMap(NoteLayout.init(rawValue:)) ?? .CONTINUOUS)
    }

    @MainActor static var style: NoteStyle {
        let kept = choice()
        let layout = UserDefaults.standard.string(forKey: "new-note-layout") == nil ? nil : kept.layout
        return NoteStyle(template: kept.template, size: kept.size, color: nil, layout: layout)
    }

    @MainActor static func keep(_ choice: NoteStyleChoice) {
        let d = UserDefaults.standard
        d.set(choice.template.rawValue, forKey: "new-note-template")
        d.set(choice.size.rawValue, forKey: "new-note-size")
        d.set(choice.layout.rawValue, forKey: "new-note-layout")
    }
}

extension PaperTemplate {
    var group: Int {
        switch self {
        case .CORNELL, .MUSIC: 1
        case .CHECKLIST, .WEEKLY, .MONTHLY: 2
        default: 0
        }
    }

    var label: String {
        switch self {
        case .PLAIN: uiText("빈 페이지")
        case .RULED: uiText("줄")
        case .RULED_NARROW: uiText("좁은 줄")
        case .RULED_WIDE: uiText("넓은 줄")
        case .GRID: uiText("격자")
        case .GRID_NARROW: uiText("좁은 격자")
        case .GRID_WIDE: uiText("넓은 격자")
        case .DOT: uiText("점")
        case .DOT_NARROW: uiText("좁은 점")
        case .DOT_WIDE: uiText("넓은 점")
        case .OXFORD: uiText("옥스퍼드")
        case .CORNELL: uiText("코넬 노트")
        case .MUSIC: uiText("오선지")
        case .CHECKLIST: uiText("체크리스트")
        case .WEEKLY: uiText("주간 계획")
        case .MONTHLY: uiText("월간 계획")
        }
    }
}

@MainActor
private enum SheetImages {
    static var made: [String: CGImage] = [:]
    static func image(_ template: PaperTemplate, _ size: CGSize) -> CGImage? {
        let key = "\(template.rawValue)/\(Int(size.width))x\(Int(size.height))"
        if let image = made[key] { return image }
        let image = template.preview(size: size)
        made[key] = image
        return image
    }
}

struct NoteStylePicker: View {
    @Bindable var choice: NoteStyleChoice
    var sizeEditable = true
    var showsColor = false
    var showsKeep = true
    @State private var group: Int
    @State private var rowWidth: CGFloat = 0

    init(choice: NoteStyleChoice, sizeEditable: Bool = true, showsColor: Bool = false, showsKeep: Bool = true) {
        self.choice = choice
        self.sizeEditable = sizeEditable
        self.showsColor = showsColor
        self.showsKeep = showsKeep
        _group = State(initialValue: choice.template.group)
    }

    private static let columns = 6
    private static let gap: CGFloat = 12
    private var sheetWidth: CGFloat {
        max(72, ((rowWidth - Self.gap * CGFloat(Self.columns - 1)) / CGFloat(Self.columns)).rounded(.down))
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Pills(options: [uiText("기본"), uiText("학업"), uiText("계획")], chosen: group, label: uiText("노트 스타일")) { group = $0 }
            sheets
            line(uiText("용지 방향")) {
                Pills(options: [uiText("세로"), uiText("가로")], chosen: choice.size == .PORTRAIT ? 0 : 1, label: uiText("용지 방향")) {
                    choice.size = $0 == 0 ? .PORTRAIT : .LANDSCAPE
                }
                .disabled(!sizeEditable)
                .opacity(sizeEditable ? 1 : 0.45)
                .help(sizeEditable ? "" : uiText("쓰기 전에만 용지 방향을 바꿀 수 있어요."))
            }
            line(uiText("넘기는 방향")) {
                Pills(options: [uiText("상하 (이어서 보기)"), uiText("좌우 (한 페이지씩)")],
                      chosen: choice.layout == .CONTINUOUS ? 0 : 1, label: uiText("넘기는 방향")) {
                    choice.layout = $0 == 0 ? .CONTINUOUS : .SINGLE
                }
            }
            if showsColor {
                line(uiText("배경 색상")) { swatches }
            }
            if showsKeep {
                Toggle(uiText("새 노트도 이 스타일로 시작"), isOn: $choice.keep)
                    .toggleStyle(.checkbox)
                    .font(.pen(14))
                    .foregroundStyle(Pal.ink)
            }
        }
        .padding(.horizontal, 24)
        .padding(.bottom, 8)
    }

    private var sheets: some View {
        let shown = PaperTemplate.allCases.filter { $0.group == group }
        let width = sheetWidth
        let height = (width / choice.size.aspect).rounded()
        let spacing = max(0, (rowWidth - width * CGFloat(Self.columns)) / CGFloat(Self.columns - 1))
        return LazyVGrid(columns: Array(repeating: GridItem(.fixed(width), spacing: spacing), count: Self.columns),
                         alignment: .leading, spacing: 14) {
            ForEach(shown, id: \.self) { template in
                sheet(template, width: width, height: height)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { rowWidth = $0 }
    }

    private func sheet(_ template: PaperTemplate, width: CGFloat, height: CGFloat) -> some View {
        let on = template == choice.template
        return Button { choice.template = template } label: {
            VStack(spacing: 6) {
                Group {
                    if let image = SheetImages.image(template, CGSize(width: width, height: height)) {
                        Image(decorative: image, scale: 2).resizable()
                    } else { Color.white }
                }
                .frame(width: width, height: height)
                .clipShape(RoundedRectangle(cornerRadius: 6))
                .overlay(RoundedRectangle(cornerRadius: 6).strokeBorder(on ? Pal.accent : Pal.border, lineWidth: on ? 3 : 1))
                Text(template.label)
                    .font(.pen(13, on))
                    .foregroundStyle(on ? Pal.accent : Pal.ink)
                    .lineLimit(1)
            }
            .frame(width: width)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(template.label)
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    private var swatches: some View {
        HStack(spacing: 8) {
            ForEach(NoteStyleDefaults.colors, id: \.self) { color in
                let on = color == choice.color
                Button { choice.color = color } label: {
                    Circle()
                        .fill(Color(nsColor: NSColor(ink: color)))
                        .overlay(Circle().strokeBorder(Pal.border, lineWidth: 1))
                        .frame(width: 24, height: 24)
                        .padding(3)
                        .overlay(Circle().strokeBorder(on ? Pal.accent : .clear, lineWidth: 2))
                        .contentShape(Circle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(uiText(color == NoteStyleDefaults.white ? "흰색 배경" : "배경 색상"))
                .accessibilityAddTraits(on ? .isSelected : [])
            }
        }
    }

    private func line<Content: View>(_ title: String, @ViewBuilder _ content: () -> Content) -> some View {
        HStack(spacing: 12) {
            Text(title).font(.pen(14, true)).foregroundStyle(Pal.muted)
            Spacer(minLength: 8)
            content()
        }
    }
}

struct PdfTurnPicker: View {
    @Bindable var choice: NoteStyleChoice

    var body: some View {
        HStack(spacing: 12) {
            Text(uiText("넘기는 방향")).font(.pen(14, true)).foregroundStyle(Pal.muted)
            Spacer(minLength: 8)
            Pills(options: [uiText("상하 (이어서 보기)"), uiText("좌우 (한 페이지씩)")],
                  chosen: choice.layout == .CONTINUOUS ? 0 : 1, label: uiText("넘기는 방향")) {
                choice.layout = $0 == 0 ? .CONTINUOUS : .SINGLE
            }
        }
        .padding(.horizontal, 24)
    }
}

private struct Pills: View {
    let options: [String]
    let chosen: Int
    let label: String
    let pick: (Int) -> Void

    var body: some View {
        HStack(spacing: 2) {
            ForEach(options.indices, id: \.self) { i in
                let on = i == chosen
                Button { pick(i) } label: {
                    Text(options[i])
                        .font(.pen(13, on))
                        .foregroundStyle(on ? Pal.ink : Pal.muted)
                        .padding(.horizontal, 14)
                        .frame(height: 30)
                        .background(Capsule().fill(on ? Pal.paper : .clear))
                        .overlay(Capsule().strokeBorder(on ? Pal.border : .clear, lineWidth: 1))
                        .contentShape(Capsule())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("\(label), \(options[i])")
                .accessibilityAddTraits(on ? .isSelected : [])
            }
        }
        .padding(3)
        .background(Capsule().fill(Pal.neutral))
    }
}
