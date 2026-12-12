import AppKit
import PenLensSync
import SwiftUI

enum EditTool: String, CaseIterable {
    case hand
    case text, pen, highlighter, eraser, lasso

    var label: String {
        switch self {
        case .hand: uiText("tool.hand")
        case .text: uiText("tool.text")
        case .pen: uiText("pen.title")
        case .highlighter: uiText("tool.highlighter")
        case .eraser: uiText("eraser.title")
        case .lasso: uiText("tool.lasso_mac")
        }
    }

    var help: String {
        switch self {
        case .hand: uiText("tool.hand_d")
        case .text: uiText("tool.text")
        case .pen: uiText("tool.pen_d")
        case .highlighter: uiText("tool.highlighter_d")
        case .eraser: uiText("tool.eraser_d")
        case .lasso: uiText("tool.lasso_d")
        }
    }

    var hasCard: Bool { self == .pen || self == .highlighter || self == .eraser || self == .lasso }

    var icon: String {
        switch self {
        case .hand: "ic_hand"
        case .text: "ic_keyboard"
        case .pen: "ic_pen_line"
        case .highlighter: "ic_highlighter"
        case .eraser: "ic_eraser"
        case .lasso: "ic_lasso"
        }
    }
}

@MainActor @Observable
final class EditState {
    static let colors: [UInt32] = [0xFF25_2525, 0xFFFF_3636, 0xFF14_47FF, 0xFF37_D366, 0xFFFF_C000]
    static let sizes: [Float] = [0.3, 0.6, 1.2]
    static let toolChanged = Notification.Name("kr.penlens.edit-tool")
    static var brushes: [(InkStroke.Brush, String, String)] { [
        (.ballpoint, uiText("pen.ballpoint"), "ic_pen_line"), (.fountain, uiText("pen.fountain"), "ic_pen_tool"), (.pencil, uiText("pen.pencil"), "ic_pencil"),
        (.brush, uiText("pen.brush"), "ic_brush"), (.calligraphy, uiText("pen.calligraphy"), "ic_feather"),
    ] }

    var tool: EditTool = .pen {
        didSet {
            if tool == .text, oldValue != .text { toolBeforeText = oldValue }
            save()
            NotificationCenter.default.post(name: EditState.toolChanged, object: self)
        }
    }
    var toolBeforeText: EditTool = .pen
    var reading = false {
        didSet {
            guard reading != oldValue else { return }
            NotificationCenter.default.post(name: EditState.toolChanged, object: self)
        }
    }
    let text = TextEditState()
    var pressure = true { didSet { save() } }
    var straightHighlighter = true { didSet { save() } }
    var markOpacity: Float = 0.4 { didSet { save() } }
    var areaEraser = false { didSet { save() } }
    var eraserSize = 20 { didSet { save() } }
    var eraseHighlighterOnly = false { didSet { save() } }
    var lassoRect = false { didSet { save() } }
    var pageWidth: CGFloat = 800
    @ObservationIgnored var cardOpen = false
    @ObservationIgnored var cardClosedAt = Date.distantPast
    var brush: InkStroke.Brush = .ballpoint { didSet { save() } }
    var penColor: UInt32 = 0xFF25_2525 { didSet { save() } }
    var penGradient = 0 { didSet { save() } }
    var penSize: Float = 0.6 { didSet { save() } }
    var markColor: UInt32 = 0xFFF7_EB00 { didSet { save() } }
    var markSize: Float = 0.6 { didSet { save() } }
    var canUndo = false
    var canRedo = false
    var hasSelection = false
    private var loading = true

    init() {
        let d = UserDefaults.standard
        tool = .pen
        if let raw = d.string(forKey: "edit-tool"), let t = EditTool(rawValue: raw), t != .text { toolBeforeText = t; tool = t }
        if let raw = d.string(forKey: "edit-brush"), let b = InkStroke.Brush(rawValue: raw) { brush = b }
        if d.object(forKey: "edit-pen-color") != nil { penColor = UInt32(truncatingIfNeeded: d.integer(forKey: "edit-pen-color")) }
        penGradient = InkGradients.ids.contains(d.integer(forKey: "edit-pen-gradient")) ? d.integer(forKey: "edit-pen-gradient") : 0
        if d.object(forKey: "edit-pen-size") != nil { penSize = min(5, max(0.1, d.float(forKey: "edit-pen-size"))) }
        if d.object(forKey: "edit-mark-color") != nil { markColor = UInt32(truncatingIfNeeded: d.integer(forKey: "edit-mark-color")) }
        if d.object(forKey: "edit-mark-size") != nil { markSize = min(5, max(0.1, d.float(forKey: "edit-mark-size"))) }
        if d.object(forKey: "edit-pressure") != nil { pressure = d.bool(forKey: "edit-pressure") }
        if d.object(forKey: "edit-straight-mark") != nil { straightHighlighter = d.bool(forKey: "edit-straight-mark") }
        if d.object(forKey: "edit-mark-opacity") != nil { markOpacity = min(1, max(0.1, d.float(forKey: "edit-mark-opacity"))) }
        areaEraser = d.bool(forKey: "edit-area-eraser")
        if d.object(forKey: "edit-eraser-size") != nil { eraserSize = min(60, max(4, d.integer(forKey: "edit-eraser-size"))) }
        eraseHighlighterOnly = d.bool(forKey: "edit-erase-marks-only")
        lassoRect = d.bool(forKey: "edit-lasso-rect")
        loading = false
    }

    private func save() {
        guard !loading else { return }
        let d = UserDefaults.standard
        d.set(tool.rawValue, forKey: "edit-tool")
        d.set(brush.rawValue, forKey: "edit-brush")
        d.set(Int(penColor), forKey: "edit-pen-color")
        d.set(penGradient, forKey: "edit-pen-gradient")
        d.set(penSize, forKey: "edit-pen-size")
        d.set(Int(markColor), forKey: "edit-mark-color")
        d.set(markSize, forKey: "edit-mark-size")
        d.set(pressure, forKey: "edit-pressure")
        d.set(straightHighlighter, forKey: "edit-straight-mark")
        d.set(markOpacity, forKey: "edit-mark-opacity")
        d.set(areaEraser, forKey: "edit-area-eraser")
        d.set(eraserSize, forKey: "edit-eraser-size")
        d.set(eraseHighlighterOnly, forKey: "edit-erase-marks-only")
        d.set(lassoRect, forKey: "edit-lasso-rect")
    }

    var color: UInt32 {
        get { tool == .highlighter ? markColor : penColor }
        set { if tool == .highlighter { markColor = newValue } else { penColor = newValue; penGradient = 0 } }
    }

    var size: Float {
        get { tool == .highlighter ? markSize : penSize }
        set { if tool == .highlighter { markSize = newValue } else { penSize = newValue } }
    }

    func width(highlighter: Bool) -> Float {
        guard highlighter else { return 0.0025 * penSize / 0.6 }
        let r = max(markSize / 0.6, 0.3)
        return 0.018 * (r <= 3 ? r : 3 + (r - 3) * 0.5)
    }

    func inkColor(highlighter: Bool) -> UInt32 {
        let alpha = UInt32((markOpacity * 255).rounded())
        return highlighter ? (markColor & 0x00FF_FFFF) | (alpha << 24) : penColor | 0xFF00_0000
    }

    func inkGradient(highlighter: Bool) -> Int { highlighter ? 0 : penGradient }

    func pickGradient(_ id: Int) {
        penColor = InkGradients.first(id) | 0xFF00_0000
        penGradient = id
    }

    func range(highlighter: Bool) -> ClosedRange<Float> { highlighter ? 0.3...5 : 0.1...5 }
}

extension Color {
    init(ink: UInt32) {
        self.init(.sRGB, red: Double((ink >> 16) & 0xFF) / 255, green: Double((ink >> 8) & 0xFF) / 255,
                  blue: Double(ink & 0xFF) / 255, opacity: 1)
    }
}

struct EditToolbar: View {
    @Bindable var state: EditState
    let act: (EditAction) -> Void
    @State private var card: EditTool?

    var body: some View {
        ScrollView(.horizontal) {
            if state.tool == .text {
                TextToolbar(text: state.text, handwriting: { state.tool = state.toolBeforeText == .text ? .pen : state.toolBeforeText },
                            insertBox: { act(.textBox) }, math: { act(.math) }, calculator: { act(.calculator) })
            } else {
                row
            }
        }
        .scrollIndicators(.never)
        .frame(maxWidth: .infinity, alignment: .leading)
        .frame(height: 52)
        .background(Pal.paper)
    }

    private var row: some View {
        HStack(spacing: 2) {
            ForEach([EditTool.text, .pen, .highlighter, .eraser, .lasso, .hand], id: \.self) { tool in
                IconButton(icon: tool.icon, help: tool.help, selected: state.tool == tool, box: 40) {
                    if state.tool == tool, tool.hasCard { card = tool; state.cardOpen = true } else { state.tool = tool }
                }
                .popover(isPresented: Binding(get: { card == tool }, set: { open in
                    if !open { card = nil; state.cardOpen = false; state.cardClosedAt = Date() }
                }), arrowEdge: .bottom) {
                    ToolCard(state: state, tool: tool) { card = nil; state.cardOpen = false; state.cardClosedAt = Date(); act($0) }
                        .escCloses("tool") { card = nil; state.cardOpen = false; state.cardClosedAt = Date() }
                }
            }
            divider
            IconButton(icon: "ic_undo_2", help: uiText("tool.undo_z"), box: 40) { act(.undo) }
                .disabled(!state.canUndo).opacity(state.canUndo ? 1 : 0.35)
            IconButton(icon: "ic_redo_2", help: uiText("tool.redo_z"), box: 40) { act(.redo) }
                .disabled(!state.canRedo).opacity(state.canRedo ? 1 : 0.35)
            divider
            if state.tool == .pen || state.tool == .highlighter {
                ForEach(EditState.colors, id: \.self) { ink in swatch(ink) }
                divider
                ForEach(Array(EditState.sizes.enumerated()), id: \.offset) { index, size in
                    sizeDot(size, index)
                }
                divider
            }
            if state.tool == .lasso, state.hasSelection {
                IconButton(icon: "ic_scissors", help: uiText("tool.cut_x"), box: 40) { act(.cut) }
                IconButton(icon: "ic_copy", help: uiText("tool.copy_c"), box: 40) { act(.copy) }
                IconButton(icon: "ic_trash_2", help: uiText("tool.delete"), box: 40) { act(.delete) }
                divider
            }
            IconButton(icon: "ic_clipboard_paste", help: uiText("tool.paste_v"), box: 40) { act(.paste) }
            IconButton(icon: "ic_image_plus", help: uiText("tool.image"), box: 40) { act(.picture) }
            IconButton(icon: "ic_sigma", help: uiText("수식 넣기"), box: 40) { act(.math) }
            IconButton(icon: "ic_calculator", help: uiText("공학용 계산기"), box: 40) { act(.calculator) }
        }
        .padding(.horizontal, 10)
        .frame(height: 52)
    }

    private var divider: some View {
        Rectangle().fill(Pal.border).frame(width: 1, height: 24).padding(.horizontal, 6)
    }

    private func swatch(_ ink: UInt32) -> some View {
        let chosen = state.color & 0x00FF_FFFF == ink & 0x00FF_FFFF && (state.tool == .highlighter || state.penGradient == 0)
        return Button { state.color = ink } label: {
            Circle().fill(Color(ink: ink)).frame(width: 22, height: 22)
                .overlay(Circle().strokeBorder(Pal.paper, lineWidth: chosen ? 2 : 0).padding(2))
                .overlay(Circle().strokeBorder(chosen ? Color(ink: ink) : Pal.quiet.opacity(0.6), lineWidth: chosen ? 2 : 1).padding(-2))
                .frame(width: 34, height: 40)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .help(uiText("tool.color"))
    }

    private func sizeDot(_ size: Float, _ index: Int) -> some View {
        let chosen = abs(state.size - size) < 0.001
        return Button { state.size = size } label: {
            Circle().fill(chosen ? Pal.accent : Pal.ink).frame(width: CGFloat(6 + index * 4), height: CGFloat(6 + index * 4))
                .frame(width: 34, height: 40)
                .background(RoundedRectangle(cornerRadius: 10).fill(chosen ? Pal.accent.opacity(0.12) : .clear))
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .help([uiText("tool.fine"), uiText("tool.medium"), uiText("text.bold")][index])
    }
}

enum EditAction {
    case undo, redo, cut, copy, paste, delete, picture, textBox, clearPage, selectAll, addPage(PageSource)
    case math, calculator
}

enum PageSource: CaseIterable {
    case blank, duplicate
    case images
    case pdf

    static func choices(for kind: LocalNote.Kind) -> [Self] { kind == .pdf ? [.blank, .duplicate] : allCases }

    var label: String {
        switch self {
        case .blank: uiText("addpage.blank")
        case .duplicate: uiText("addpage.duplicate")
        case .images: uiText("addpage.images")
        case .pdf: uiText("addpage.pdf")
        }
    }

    var icon: String {
        switch self {
        case .blank: "ic_file_plus"
        case .duplicate: "ic_copy_plus"
        case .images: "ic_image_plus"
        case .pdf: "ic_file_text"
        }
    }
}
