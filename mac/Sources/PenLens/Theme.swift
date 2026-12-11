import AppKit
import SwiftUI

extension Color {
    init(argb: UInt32) {
        self.init(.sRGB, red: Double((argb >> 16) & 0xFF) / 255, green: Double((argb >> 8) & 0xFF) / 255,
                  blue: Double(argb & 0xFF) / 255, opacity: Double((argb >> 24) & 0xFF) / 255)
    }
}

extension NSColor {
    convenience init(argb: UInt32) {
        self.init(srgbRed: CGFloat((argb >> 16) & 0xFF) / 255, green: CGFloat((argb >> 8) & 0xFF) / 255,
                  blue: CGFloat(argb & 0xFF) / 255, alpha: CGFloat((argb >> 24) & 0xFF) / 255)
    }

    static func pen(_ light: UInt32, _ dark: UInt32) -> NSColor {
        NSColor(name: nil) { appearance in
            NSColor(argb: appearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua ? dark : light)
        }
    }
}

extension Color {
    init(light: UInt32, dark: UInt32) { self.init(nsColor: .pen(light, dark)) }
}

enum Pal {
    static let ink = Color(light: 0xFF1F_2330, dark: 0xFFE3_E6EC)
    static let muted = Color(light: 0xFF5B_6476, dark: 0xFFA7_AFBD)
    static let quiet = Color(light: 0xFF62_6B79, dark: 0xFF8E_97A6)
    static let bg = Color(light: 0xFFF8_F9FB, dark: 0xFF15_171B)
    static let paper = Color(light: 0xFFFF_FFFF, dark: 0xFF1F_2228)
    static let rail = Color(light: 0xFFFF_FFFF, dark: 0xFF1C_1F26)
    static let canvas = Color(light: 0xFFED_EFF3, dark: 0xFF10_1215)
    static let canvasNS = NSColor.pen(0xFFED_EFF3, 0xFF10_1215)
    static let neutral = Color(light: 0xFFF4_F5F8, dark: 0xFF27_2B32)
    static let border = Color(light: 0xFFDC_E1EA, dark: 0xFF37_3C46)
    static let accent = Color(light: 0xFF36_4D9B, dark: 0xFF93_A8F2)
    static let active = Color(light: 0xFFE8_EDFC, dark: 0xFF28_3152)
    static let danger = Color(light: 0xFFA3_2F3B, dark: 0xFFF0_939B)
    static let dangerBg = Color(light: 0xFFFC_EEF0, dark: 0xFF3A_2328)
    static let press = Color(light: 0x1A20_2431, dark: 0x1AE3_E6EC)
    static let hover = Color(light: 0x0F20_2431, dark: 0x0FE3_E6EC)
    static let glass = Color(light: 0xF2FF_FFFF, dark: 0xF21F_2228)
    static let toast = Color(light: 0xF020_2431, dark: 0xF03A_3F4A)
    static let chip = Color(light: 0xFFEE_EDF6, dark: 0xFF2A_2E38)
    static let chipInk = Color(light: 0xFF30_323B, dark: 0xFFE3_E6EC)
    static let chosen = Color(light: 0xFFB8_C5EB, dark: 0xFF4A_5A8F)
    static let ok = Color(light: 0xFF21_6645, dark: 0xFF7E_C99E)
    static let okBg = Color(light: 0xFFEA_F5EF, dark: 0xFF1B_3025)
    static let warn = Color(light: 0xFF8A_5A14, dark: 0xFFE5_B967)
    static let warnBg = Color(light: 0xFFFB_F4E6, dark: 0xFF33_2919)
    static let warnBorder = Color(light: 0xFFE8_D5B0, dark: 0xFF57_4525)
    static let dangerBorder = Color(light: 0xFFEB_C5CA, dark: 0xFF5E_343C)
    static let borderSoft = Color(light: 0xFFE7_EBF1, dark: 0xFF2C_3039)
    static let sideRail = Color(light: 0xFFF0_F1F4, dark: 0xFF1A_1D22)
    static let folders: [UInt32] = [0xFFA3_ABB8, 0xFF5B_8DEF, 0xFFF5_C451, 0xFFF3_9A4A, 0xFFE8_6A6A, 0xFF5D_B884, 0xFF9A_7BE3, 0xFFE8_83B5]
}

enum NoteDark {
    static let key = "noteDark"
    static var on: Bool { UserDefaults.standard.object(forKey: key) as? Bool ?? true }
    static func active(_ appearance: NSAppearance) -> Bool {
        on && appearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua
    }
    static let changed = Notification.Name("kr.penlens.note-dark-changed")

    static func set(_ value: Bool) {
        UserDefaults.standard.set(value, forKey: key)
        NotificationCenter.default.post(name: changed, object: nil)
    }
}

@MainActor @Observable
final class DarkScreen {
    private(set) var on = false
    @ObservationIgnored private var watch: NSKeyValueObservation?

    init() {
        watch = NSApplication.shared.observe(\.effectiveAppearance, options: [.initial, .new]) { [weak self] app, _ in
            let dark = app.effectiveAppearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua
            MainActor.assumeIsolated { self?.on = dark }
        }
    }
}

struct NoteColorsCommand: View {
    let screen: DarkScreen
    @AppStorage(NoteDark.key) private var noteDark = true

    var body: some View {
        Toggle(uiText("menu.note_invert"), isOn: Binding(get: { noteDark }, set: { NoteDark.set($0) }))
            .keyboardShortcut("i", modifiers: [.command, .shift])
            .disabled(!screen.on)
    }
}

enum ScreenMode: String, CaseIterable {
    case system, light, dark

    static let key = "screenMode"
    static var current: ScreenMode { ScreenMode(rawValue: UserDefaults.standard.string(forKey: key) ?? "") ?? .system }

    var label: String {
        switch self {
        case .system: uiText("set.screen_system")
        case .light: uiText("set.screen_light")
        case .dark: uiText("set.screen_dark")
        }
    }

    @MainActor func apply() {
        NSApplication.shared.appearance = switch self {
        case .system: nil
        case .light: NSAppearance(named: .aqua)
        case .dark: NSAppearance(named: .darkAqua)
        }
    }
}

extension EnvironmentValues {
    @Entry var titleInset: CGFloat = 28
}

extension Font {
    static func pen(_ size: CGFloat, _ bold: Bool = false) -> Font { .system(size: size, weight: bold ? .medium : .regular) }
}

struct IconData {
    struct Shape {
        let d: String
        let fill: UInt32?
        let stroke: UInt32?
        let width: CGFloat
        let roundCap: Bool
        let roundJoin: Bool
    }

    let viewport: CGFloat
    let shapes: [Shape]

    private nonisolated(unsafe) static var cache: [String: Path] = [:]
    private static let lock = NSLock()

    static func path(_ d: String) -> Path {
        lock.lock(); defer { lock.unlock() }
        if let made = cache[d] { return made }
        var path = Path()
        let parts = d.split(separator: " ")
        var i = 0
        func n() -> CGFloat { defer { i += 1 }; return CGFloat(Double(parts[i]) ?? 0) }
        while i < parts.count {
            let op = parts[i]; i += 1
            switch op {
            case "M": path.move(to: CGPoint(x: n(), y: n()))
            case "L": path.addLine(to: CGPoint(x: n(), y: n()))
            case "C":
                let c1 = CGPoint(x: n(), y: n()), c2 = CGPoint(x: n(), y: n())
                path.addCurve(to: CGPoint(x: n(), y: n()), control1: c1, control2: c2)
            case "Q":
                let c = CGPoint(x: n(), y: n())
                path.addQuadCurve(to: CGPoint(x: n(), y: n()), control: c)
            case "Z": path.closeSubpath()
            default: break
            }
        }
        cache[d] = path
        return path
    }
}

struct Icon: View {
    let name: String
    var size: CGFloat = 24
    var tint: Color? = Pal.ink

    var body: some View {
        Canvas { context, canvas in
            guard let data = IconData.all[name] else { return }
            let scale = canvas.width / data.viewport
            for shape in data.shapes {
                let path = IconData.path(shape.d).applying(CGAffineTransform(scaleX: scale, y: scale))
                if let fill = shape.fill { context.fill(path, with: .color(tint ?? Color(argb: fill))) }
                if let stroke = shape.stroke, shape.width > 0 {
                    context.stroke(path, with: .color(tint ?? Color(argb: stroke)),
                                   style: StrokeStyle(lineWidth: shape.width * scale, lineCap: shape.roundCap ? .round : .butt,
                                                      lineJoin: shape.roundJoin ? .round : .miter))
                }
            }
        }
        .frame(width: size, height: size)
        .accessibilityHidden(true)
    }
}

struct IconButton: View {
    let icon: String
    let help: String
    var selected = false
    var tint: Color = Pal.ink
    var box: CGFloat = 44
    var size: CGFloat = 24
    var spoken: String? = nil
    let action: () -> Void
    @State private var hovering = false

    var body: some View {
        Button(action: action) {
            Icon(name: icon, size: size, tint: selected ? Pal.accent : tint)
                .frame(width: box, height: box)
                .background(RoundedRectangle(cornerRadius: 12).fill(selected ? Pal.active : hovering ? Pal.hover : .clear))
                .contentShape(Rectangle())
        }
        .buttonStyle(PressStyle(radius: 12))
        .onHover { hovering = $0 }
        .help(help)
        .accessibilityLabel(spoken ?? help)
        .accessibilityValue(spoken == nil ? "" : help)
    }
}

enum Motion {
    static let easeOut = Animation.timingCurve(0, 0, 0.58, 1, duration: 0.16)
    static let press = Animation.timingCurve(0, 0, 0.58, 1, duration: 0.12)
    static let settle = Animation.timingCurve(0.2, 0.8, 0.2, 1, duration: 0.2)
}

struct PressStyle: ButtonStyle {
    var radius: CGFloat = 12
    var gives = false
    func makeBody(configuration: Configuration) -> some View {
        PressBody(configuration: configuration, radius: radius, gives: gives)
    }

    private struct PressBody: View {
        let configuration: ButtonStyleConfiguration
        let radius: CGFloat
        let gives: Bool
        @Environment(\.accessibilityReduceMotion) private var still
        var body: some View {
            configuration.label
                .overlay(RoundedRectangle(cornerRadius: radius).fill(configuration.isPressed ? Pal.press : .clear))
                .scaleEffect(gives && configuration.isPressed && !still ? 0.97 : 1)
                .animation(still ? nil : Motion.press, value: configuration.isPressed)
        }
    }
}

struct SelectionMark: View {
    var radius: CGFloat = 6
    var body: some View {
        RoundedRectangle(cornerRadius: radius).fill(Pal.accent.opacity(0.06))
            .overlay(alignment: .leading) { RoundedRectangle(cornerRadius: 1.5).fill(Pal.accent).frame(width: 3, height: 20) }
    }
}

struct PenButton: View {
    enum Style { case plain, outline, primary, active, danger }
    let label: String
    var icon: String? = nil
    var style: Style = .plain
    var size: CGFloat = 14
    var height: CGFloat = 40
    var leading = false
    let action: () -> Void
    @State private var hovering = false

    private var fg: Color {
        switch style {
        case .primary: Pal.paper
        case .active: Pal.accent
        case .danger: Pal.danger
        default: Pal.muted
        }
    }

    private var bg: Color {
        switch style {
        case .primary: Pal.accent
        case .active: Pal.active
        case .outline: Pal.paper
        case .danger: Pal.dangerBg
        case .plain: hovering ? Pal.hover : .clear
        }
    }

    var body: some View {
        Button(action: action) {
            HStack(spacing: 6) {
                if let icon { Icon(name: icon, size: 19, tint: fg) }
                Text(label).font(.pen(size, true)).foregroundStyle(fg).lineLimit(1).truncationMode(.tail)
                if leading { Spacer(minLength: 0) }
            }
            .padding(.horizontal, 10)
            .frame(height: height)
            .background(RoundedRectangle(cornerRadius: 10).fill(bg))
            .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(style == .outline ? Pal.border : .clear, lineWidth: 1))
            .contentShape(Rectangle())
        }
        .buttonStyle(PressStyle(radius: 10, gives: true))
        .onHover { hovering = $0 }
    }
}

struct DottedRule: View {
    var body: some View {
        Canvas { context, size in
            var line = Path()
            line.move(to: CGPoint(x: 0, y: size.height / 2))
            line.addLine(to: CGPoint(x: size.width, y: size.height / 2))
            context.stroke(line, with: .color(Pal.border), style: StrokeStyle(lineWidth: 1.5, dash: [2, 3]))
        }
        .frame(height: 3)
    }
}

struct RowPlate: ViewModifier {
    var radius: CGFloat = 12
    var selected = false
    @State private var hovering = false
    func body(content: Content) -> some View {
        content
            .background(RoundedRectangle(cornerRadius: radius).fill(selected ? Pal.active : hovering ? Pal.hover : .clear))
            .onHover { hovering = $0 }
    }
}

struct RowStyle: ButtonStyle {
    var radius: CGFloat = 12
    var selected = false
    var marked = false
    func makeBody(configuration: Configuration) -> some View {
        RowBody(configuration: configuration, radius: radius, selected: selected, marked: marked)
    }

    private struct RowBody: View {
        let configuration: ButtonStyleConfiguration
        let radius: CGFloat
        let selected: Bool
        let marked: Bool
        @State private var hovering = false
        @Environment(\.accessibilityReduceMotion) private var still
        var body: some View {
            configuration.label
                .background {
                    if marked && selected { SelectionMark(radius: radius) }
                    else {
                        RoundedRectangle(cornerRadius: radius)
                            .fill(selected ? Pal.active : configuration.isPressed ? Pal.press : hovering ? Pal.hover : .clear)
                    }
                }
                .scaleEffect(marked && configuration.isPressed && !still ? 0.97 : 1)
                .animation(still ? nil : Motion.press, value: configuration.isPressed)
                .onHover { hovering = $0 }
        }
    }
}
