import AppKit
import PenLensSync
import SwiftUI

struct ToolCard: View {
    @Bindable var state: EditState
    let tool: EditTool
    var sizes = false
    let act: (EditAction) -> Void
    let close: () -> Void

    var body: some View {
        switch tool {
        case .pen: PenCard(state: state, highlighter: false, sizes: sizes, close: close)
        case .highlighter: PenCard(state: state, highlighter: true, sizes: sizes, close: close)
        case .eraser: EraserCard(state: state, act: act, close: close)
        case .lasso: LassoCard(state: state, act: act, close: close)
        default: EmptyView()
        }
    }
}

struct InkSwatch: View {
    let ink: UInt32
    let chosen: Bool
    let dark: Bool
    var width: CGFloat = 28
    let pick: () -> Void

    var body: some View {
        let shown = NoteColors.shown(ink | 0xFF00_0000, dark: dark)
        Button(action: pick) {
            Circle().fill(Color(ink: shown)).frame(width: 24, height: 24)
                .overlay(Circle().strokeBorder(Pal.border, lineWidth: 1).opacity(chosen ? 0 : 0.6))
                .overlay(Circle().strokeBorder(Pal.accent, lineWidth: 2).frame(width: 32, height: 32).opacity(chosen ? 1 : 0))
                .frame(width: width, height: 40)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .help(uiText("tool.color"))
        .accessibilityAddTraits(chosen ? .isSelected : [])
    }
}

struct SizeDots: View {
    @Bindable var state: EditState

    var body: some View {
        HStack(spacing: 2) {
            ForEach(Array(EditState.sizes.enumerated()), id: \.offset) { index, size in
                let chosen = abs(state.size - size) < 0.001
                let dot = CGFloat(4 + index * 4)
                Button { state.size = size } label: {
                    Circle().fill(chosen ? Pal.accent : Pal.muted).frame(width: dot, height: dot)
                        .frame(width: 32, height: 40)
                        .background(RoundedRectangle(cornerRadius: 8).fill(chosen ? Pal.active : .clear))
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .help([uiText("tool.fine"), uiText("tool.medium"), uiText("text.bold")][index])
                .accessibilityAddTraits(chosen ? .isSelected : [])
            }
        }
    }
}

enum PenOnly {
    @MainActor static func set(_ on: Bool, _ state: EditState, overlays: Overlays) {
        state.penOnly = on
        if on { overlays.notify(uiText("펜으로만 써요. 마우스와 트랙패드는 화면만 움직여요.")) }
    }
}

struct CardSegments: View {
    let labels: [String]
    let selected: Int
    let choose: (Int) -> Void

    var body: some View {
        HStack(spacing: 2) {
            ForEach(Array(labels.enumerated()), id: \.offset) { i, label in
                let on = i == selected
                Button { choose(i) } label: {
                    Text(label).font(.system(size: 13, weight: on ? .semibold : .medium))
                        .foregroundStyle(on ? Pal.brim : Pal.muted).lineLimit(1)
                        .frame(maxWidth: .infinity).frame(height: 30)
                        .background(RoundedRectangle(cornerRadius: 7).fill(on ? Pal.active : .clear))
                        .contentShape(Rectangle())
                }
                .buttonStyle(PressStyle(radius: 7))
                .accessibilityAddTraits(on ? .isSelected : [])
            }
        }
        .padding(2)
        .background(RoundedRectangle(cornerRadius: 9).fill(Pal.neutral))
    }
}

private func levelOf(_ v: Float, _ r: ClosedRange<Float>, curve: Double = 2) -> Double {
    pow(Double(min(1, max(0, (v - r.lowerBound) / (r.upperBound - r.lowerBound)))), 1 / curve)
}

private func valueAt(_ p: Double, _ r: ClosedRange<Float>, curve: Double = 2, step: Float = 0.05) -> Float {
    let raw = r.lowerBound + (r.upperBound - r.lowerBound) * Float(pow(p, curve))
    return min(r.upperBound, max(r.lowerBound, ((raw - r.lowerBound) / step).rounded() * step + r.lowerBound))
}

private struct LevelRow: View {
    let label: String
    let value: String
    @Binding var position: Double
    let minus: () -> Void
    let plus: () -> Void

    var body: some View {
        HStack(spacing: 6) {
            Text(label).font(.pen(13, true)).foregroundStyle(Pal.muted).frame(width: 52, alignment: .leading)
            IconButton(icon: "ic_minus", help: uiText("tool.decrease", "\(label)"), box: 30, size: 18, action: minus)
            Slider(value: $position, in: 0...1).controlSize(.small)
            IconButton(icon: "ic_plus", help: uiText("tool.increase", "\(label)"), box: 30, size: 18, action: plus)
            Text(value).font(.pen(13, true)).foregroundStyle(Pal.ink).frame(width: 40, alignment: .trailing).monospacedDigit()
        }
    }
}

struct PenCard: View {
    @Bindable var state: EditState
    let highlighter: Bool
    var sizes = false
    let close: () -> Void
    @State private var more = false
    @Environment(Overlays.self) private var overlays
    @Environment(\.colorScheme) private var scheme
    @AppStorage(NoteDark.key) private var noteDark = true

    static var pens: [(InkStroke.Brush, String, String)] { [
        (.calligraphy, uiText("tool.calligraphy_pen"), "ic_feather"), (.fountain, uiText("pen.fountain"), "ic_pen_tool"), (.ballpoint, uiText("pen.ballpoint"), "ic_pen_line"),
        (.pencil, uiText("pen.pencil"), "ic_pencil"), (.brush, uiText("tool.brush"), "ic_brush"),
    ] }

    var body: some View {
        PopCard(title: highlighter ? uiText("형광펜 설정") : uiText("펜 설정"), width: 340, done: close) {
            VStack(alignment: .leading, spacing: 12) {
                shelf
                sample
                    .frame(height: 56)
                    .background(RoundedRectangle(cornerRadius: 12).fill(Color(ink: NoteColors.shown(0xFFFF_FFFF, dark: scheme == .dark && noteDark))))
                    .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(Pal.border, lineWidth: 1))
                Text(uiText("잉크 색")).font(.system(size: 13, weight: .medium)).foregroundStyle(Pal.muted)
                HStack(spacing: 0) {
                    let dark = scheme == .dark && noteDark
                    ForEach(EditState.colors, id: \.self) { ink in
                        InkSwatch(ink: ink, chosen: state.color & 0x00FF_FFFF == ink & 0x00FF_FFFF && (highlighter || state.penGradient == 0),
                                  dark: dark) { state.color = ink }
                    }
                    IconButton(icon: more ? "ic_chevron_up" : "ic_plus", help: uiText("색 더 보기"), selected: more, box: 40, size: 16) {
                        withAnimation(Motion.easeOut) { more.toggle() }
                    }
                }
                if more {
                    ColorGrid(chosen: highlighter || state.penGradient == 0 ? state.color : 0) { state.color = $0 }
                    if !highlighter {
                        GradientRow(chosen: state.penGradient) { state.pickGradient($0) }
                    }
                }
                let range = state.range(highlighter: highlighter)
                LevelRow(label: uiText("pen.size"), value: "\(Int((state.size / 0.05).rounded()))",
                         position: Binding(get: { levelOf(state.size, range) }, set: { state.size = valueAt($0, range) }),
                         minus: { state.size = min(range.upperBound, max(range.lowerBound, ((state.size - 0.05) / 0.05).rounded() * 0.05)) },
                         plus: { state.size = min(range.upperBound, max(range.lowerBound, ((state.size + 0.05) / 0.05).rounded() * 0.05)) })
                if sizes { SizeDots(state: state) }
                if highlighter {
                    LevelRow(label: uiText("pen.opacity"), value: "\(Int((state.markOpacity * 100).rounded()))",
                             position: Binding(get: { Double((state.markOpacity - 0.1) / 0.9) },
                                               set: { state.markOpacity = min(1, max(0.1, ((0.1 + 0.9 * Float($0)) / 0.05).rounded() * 0.05)) }),
                             minus: { state.markOpacity = max(0.1, state.markOpacity - 0.05) },
                             plus: { state.markOpacity = min(1, state.markOpacity + 0.05) })
                } else {
                    CardSegments(labels: [uiText("pen.fixed"), uiText("pen.pressure")], selected: state.pressure ? 1 : 0) {
                        state.pressure = $0 == 1
                    }
                    .help(uiText("tool.on_a_drawing_tablet_pen_pressure_controls_stroke_width"))
                }
                Rectangle().fill(Pal.border).frame(height: 1)
                Toggle(isOn: Binding(get: { state.penOnly }, set: { PenOnly.set($0, state, overlays: overlays) })) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(uiText("펜으로만 쓰기")).font(.system(size: 15, weight: .medium)).foregroundStyle(Pal.ink)
                        Text(uiText("태블릿 펜으로만 쓰고, 마우스와 트랙패드로 끌면 화면이 움직여요."))
                            .font(.system(size: 12)).foregroundStyle(Pal.muted).fixedSize(horizontal: false, vertical: true)
                    }
                }
                .toggleStyle(.switch)
            }
        }
    }

    private var shelf: some View {
        HStack(spacing: 4) {
            if highlighter {
                cell(uiText("tool.straight_highlighter"), "ic_highlighter", state.straightHighlighter) { state.straightHighlighter = true }
                cell(uiText("tool.freehand_highlighter"), "ic_spline", !state.straightHighlighter) { state.straightHighlighter = false }
            } else {
                ForEach(Self.pens, id: \.0) { brush, label, icon in
                    cell(label, icon, state.brush == brush) { state.brush = brush }
                }
            }
        }
    }

    private func cell(_ label: String, _ icon: String, _ chosen: Bool, _ pick: @escaping () -> Void) -> some View {
        Button(action: pick) {
            VStack(spacing: 6) {
                Icon(name: icon, size: 26, tint: chosen ? Pal.accent : Pal.ink)
                    .offset(y: chosen ? -3 : 0)
                Text(label).font(.pen(11, chosen)).foregroundStyle(chosen ? Pal.accent : Pal.muted).lineLimit(1).minimumScaleFactor(0.8)
            }
            .frame(width: 56, height: 60)
            .background(RoundedRectangle(cornerRadius: 12).fill(chosen ? Pal.active : .clear))
            .contentShape(Rectangle())
        }
        .buttonStyle(PressStyle(radius: 12))
        .help(label)
        .animation(.spring(duration: 0.25), value: chosen)
    }

    private var sample: some View {
        let dark = scheme == .dark && noteDark
        return Canvas { context, size in
            let n = 36
            let rect = CGRect(origin: .zero, size: size)
            let aspect = size.width / max(size.height, 1)
            let points = (0..<n).map { i -> InkPoint in
                let t = Float(i) / Float(n - 1)
                let p: Float = state.pressure && !highlighter ? min(1, max(0.18, 0.35 + 0.65 * sin(t * .pi))) : 1
                let y: Float = highlighter ? 0.5 : 0.5 + 0.28 * sin(t * 2 * .pi)
                return InkPoint(x: 0.08 + 0.84 * t, y: y, pressure: p)
            }
            let scale = Float(min(12, max(0.6, state.pageWidth / max(size.width, 1))))
            let width = min(state.width(highlighter: highlighter) * scale, Float(0.7 / aspect))
            let stroke = InkStroke(tool: highlighter ? .highlighter : .pen, color: state.inkColor(highlighter: highlighter),
                                   width: width, points: points, brush: highlighter ? .ballpoint : state.brush,
                                   gradient: state.inkGradient(highlighter: highlighter))
            context.withCGContext { cg in
                NoteColors.drawing(dark: dark) {
                    StrokeRenderer.draw([stroke], shapes: [StrokeRenderer.build(stroke, aspect: aspect)], in: cg, rect: rect)
                }
            }
        }
        .padding(.horizontal, 4)
        .allowsHitTesting(false)
    }
}

struct EraserCard: View {
    @Bindable var state: EditState
    let act: (EditAction) -> Void
    let close: () -> Void

    var body: some View {
        PopCard(title: uiText("eraser.title"), width: 340, done: close) {
        VStack(alignment: .leading, spacing: 12) {
            Picker("", selection: $state.areaEraser) {
                Text(uiText("eraser.stroke")).tag(false)
                Text(uiText("eraser.area")).tag(true)
            }
            .pickerStyle(.radioGroup).labelsHidden()
            LevelRow(label: uiText("eraser.size"), value: "\(state.eraserSize)",
                     position: Binding(get: { Double(state.eraserSize - 4) / 56 }, set: { state.eraserSize = 4 + Int((56 * $0).rounded()) }),
                     minus: { state.eraserSize = max(4, state.eraserSize - 1) }, plus: { state.eraserSize = min(60, state.eraserSize + 1) })
            Toggle(uiText("eraser.hl_only"), isOn: $state.eraseHighlighterOnly).toggleStyle(.switch).font(.pen(14))
            Rectangle().fill(Pal.border).frame(height: 1)
            Button { act(.clearPage) } label: {
                Text(uiText("eraser.clear_page")).font(.pen(14, true)).foregroundStyle(Pal.danger)
                    .frame(maxWidth: .infinity).frame(height: 36).contentShape(Rectangle())
            }
            .buttonStyle(PressStyle(radius: 10))
        }
        }
    }
}

struct LassoCard: View {
    @Bindable var state: EditState
    let act: (EditAction) -> Void
    let close: () -> Void

    var body: some View {
        PopCard(title: uiText("select.title"), width: 340, done: close) {
        VStack(alignment: .leading, spacing: 12) {
            Picker("", selection: $state.lassoRect) {
                Text(uiText("select.free")).tag(false)
                Text(uiText("select.rect")).tag(true)
            }
            .pickerStyle(.radioGroup).labelsHidden()
            Rectangle().fill(Pal.border).frame(height: 1)
            HStack(spacing: 8) {
                button(uiText("pm.all"), "ic_square_dashed_mouse_pointer") { act(.selectAll) }
                button(uiText("tool.paste"), "ic_clipboard_paste") { act(.paste) }
            }
        }
        }
    }

    private func button(_ label: String, _ icon: String, _ run: @escaping () -> Void) -> some View {
        Button(action: run) {
            HStack(spacing: 6) {
                Icon(name: icon, size: 18, tint: Pal.ink)
                Text(label).font(.pen(14)).foregroundStyle(Pal.ink)
            }
            .frame(maxWidth: .infinity).frame(height: 40)
            .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(Pal.border, lineWidth: 1))
            .contentShape(Rectangle())
        }
        .buttonStyle(PressStyle(radius: 10))
    }
}

struct GradientRow: View {
    let chosen: Int
    let pick: (Int) -> Void

    static var names: [String] { [
        uiText("무지개 그라데이션"), uiText("무지개색 파스텔 그라데이션"), uiText("파란색, 분홍색, 노란색 그라데이션"),
        uiText("분홍색과 복숭아색 그라데이션"), uiText("보라색과 연한 파란색 그라데이션"), uiText("보라색, 빨간색, 오렌지색 그라데이션"),
        uiText("노란색과 라임색 그라데이션"), uiText("연한 초록색, 연한 파란색, 연한 보라색 그라데이션"),
    ] }

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(uiText("그라데이션")).font(.pen(13, true)).foregroundStyle(Pal.muted)
            HStack(spacing: 4) {
                ForEach(InkGradients.ids, id: \.self) { id in
                    let on = id == chosen
                    let name = Self.names[min(id - 1, Self.names.count - 1)]
                    Button { pick(id) } label: {
                        Circle()
                            .fill(LinearGradient(colors: InkGradients.stops(id).map { Color(ink: $0) }, startPoint: .leading, endPoint: .trailing))
                            .frame(width: 26, height: 26)
                            .overlay { if on { Icon(name: "ic_check", size: 14, tint: .white).shadow(color: .black.opacity(0.35), radius: 1) } }
                            .frame(width: 34, height: 32).contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .help(name)
                    .accessibilityLabel(name)
                    .accessibilityAddTraits(on ? .isSelected : [])
                }
            }
        }
        .padding(.top, 2)
    }
}
