import SwiftUI

struct MenuEntry: Identifiable {
    let id = UUID()
    var label: String
    var icon: String? = nil
    var enabled = true
    var checked: Bool? = nil
    var chosen = false
    var danger = false
    var more = false
    let run: () -> Void
}

struct MenuSpec {
    let anchor: CGRect
    let groups: [[MenuEntry]]
    var icons: [MenuEntry] = []
    var width: CGFloat = 272
}

struct DialogButton {
    let label: String
    var enabled = true
    var keepOpen = false
    let run: () -> Void
}

struct DialogSpec: Identifiable {
    let id = UUID()
    var title: String?
    var message: String? = nil
    var width: CGFloat = 400
    var content: AnyView? = nil
    var buttons: [DialogButton] = []
    var dismissable = true
}

struct Notice: Equatable {
    let id = UUID()
    let text: String
    var action: String? = nil
    static func == (a: Notice, b: Notice) -> Bool { a.id == b.id }
}

@MainActor @Observable
final class Overlays {
    var menu: MenuSpec?
    var dialog: DialogSpec?
    var notice: Notice?
    var noticeLift: CGFloat = 0
    @ObservationIgnored private var noticeRun: (() -> Void)?

    func show(_ menu: MenuSpec) { self.menu = menu }
    func show(_ dialog: DialogSpec) { menu = nil; self.dialog = dialog }

    func notify(_ text: String, action: String? = nil, sticky: Bool = false, run: (() -> Void)? = nil) {
        let notice = Notice(text: text, action: action)
        self.notice = notice
        noticeRun = run
        guard !sticky else { return }
        Task { @MainActor in
            try? await Task.sleep(for: .seconds(5))
            if self.notice == notice { self.notice = nil }
        }
    }

    func runNotice() {
        let run = noticeRun
        notice = nil
        run?()
    }
}

struct AnchorReader: ViewModifier {
    @Binding var frame: CGRect
    func body(content: Content) -> some View {
        content.background(GeometryReader { geometry in
            Color.clear
                .onAppear { frame = geometry.frame(in: .named("root")) }
                .onChange(of: geometry.frame(in: .named("root"))) { _, new in frame = new }
        })
    }
}

extension View {
    func anchor(_ frame: Binding<CGRect>) -> some View { modifier(AnchorReader(frame: frame)) }
}

struct MenuButton: View {
    let icon: String
    let help: String
    var box: CGFloat = 44
    let menu: (CGRect) -> MenuSpec
    @Environment(Overlays.self) private var overlays
    @State private var frame: CGRect = .zero

    var body: some View {
        IconButton(icon: icon, help: help, box: box) { overlays.show(menu(frame)) }
            .anchor($frame)
    }
}

struct OverlayLayer: View {
    @Environment(Overlays.self) private var overlays

    var body: some View {
        GeometryReader { window in
            ZStack {
                if let notice = overlays.notice {
                    VStack {
                        Spacer()
                        if notice.action == nil {
                            ToastPill(text: notice.text).padding(.bottom, 24 + overlays.noticeLift)
                        } else {
                            NoticeBar(notice: notice).padding(.bottom, 80 + overlays.noticeLift)
                        }
                    }
                    .frame(maxWidth: .infinity)
                    .transition(.opacity)
                }
                if let menu = overlays.menu {
                    Color.black.opacity(0.001)
                        .onTapGesture { overlays.menu = nil }
                    MenuCard(spec: menu, window: window.size)
                }
                if let dialog = overlays.dialog {
                    DialogCard(spec: dialog, window: window.size)
                        .id(dialog.id)
                }
            }
            .animation(.easeOut(duration: 0.14), value: overlays.notice)
        }
    }
}

struct ToastPill: View {
    let text: String

    var body: some View {
        HStack(spacing: 12) {
            Icon(name: "penlens", size: 24, tint: nil)
            Text(text).font(.pen(14)).foregroundStyle(Pal.chipInk).lineLimit(2)
        }
        .padding(.leading, 16).padding(.trailing, 18)
        .frame(minHeight: 45)
        .background(Capsule().fill(Pal.chip))
        .shadow(color: .black.opacity(0.14), radius: 3, y: 1)
        .accessibilityElement(children: .combine)
    }
}

struct NoticeBar: View {
    let notice: Notice
    @Environment(Overlays.self) private var overlays

    var body: some View {
        HStack(spacing: 6) {
            Text(notice.text).font(.pen(14)).foregroundStyle(.white).frame(minHeight: 40)
            if let action = notice.action {
                Button { overlays.runNotice() } label: {
                    Text(action).font(.pen(14, true)).foregroundStyle(Color(argb: 0xFFB9_C8FF))
                        .padding(.horizontal, 10).frame(height: 40).contentShape(Rectangle())
                }
                .buttonStyle(PressStyle(radius: 10))
            }
        }
        .padding(.leading, 16)
        .padding(.trailing, notice.action == nil ? 16 : 6)
        .frame(height: 48)
        .background(RoundedRectangle(cornerRadius: 12).fill(Pal.toast))
        .shadow(color: .black.opacity(0.18), radius: 6, y: 2)
    }
}

struct MenuCard: View {
    let spec: MenuSpec
    let window: CGSize
    @Environment(Overlays.self) private var overlays
    @State private var height: CGFloat = 0

    var body: some View {
        let below = window.height - spec.anchor.maxY - 20
        let above = spec.anchor.minY - 28
        let foot: CGFloat = spec.icons.isEmpty ? 0 : 60
        let upward = height > below && above > below
        let room = max(140, (upward ? above : below) - foot)
        let right = spec.anchor.midX > window.width / 2
        let x = min(max(8, right ? spec.anchor.maxX - spec.width : spec.anchor.minX), window.width - spec.width - 8)
        let y = upward ? spec.anchor.minY - height - 4 : spec.anchor.maxY + 4
        card(room: room)
            .frame(width: spec.width)
            .fixedSize(horizontal: false, vertical: true)
            .background(GeometryReader { g in Color.clear.onAppear { height = g.size.height } })
            .position(x: x + spec.width / 2, y: y + height / 2)
            .opacity(height == 0 ? 0 : 1)
    }

    private var indent: Bool { spec.groups.contains { $0.contains { $0.icon != nil } } }

    private func card(room: CGFloat) -> some View {
        VStack(spacing: 0) {
            ScrollView {
                VStack(spacing: 0) {
                    ForEach(Array(spec.groups.filter { !$0.isEmpty }.enumerated()), id: \.offset) { index, group in
                        if index > 0 { DottedRule().padding(.horizontal, 18).padding(.vertical, 4) }
                        ForEach(group) { row($0) }
                    }
                }
                .padding(.vertical, 6)
            }
            .scrollIndicators(.never)
            .frame(maxHeight: room)
            .fixedSize(horizontal: false, vertical: true)
            if !spec.icons.isEmpty {
                DottedRule().padding(.horizontal, 18).padding(.bottom, 2)
                HStack(spacing: 0) {
                    ForEach(spec.icons) { entry in
                        IconButton(icon: entry.icon ?? "ic_x", help: entry.label, box: 48) {
                            overlays.menu = nil
                            entry.run()
                        }
                        .frame(maxWidth: .infinity)
                        .disabled(!entry.enabled)
                        .opacity(entry.enabled ? 1 : 0.4)
                    }
                }
                .frame(height: 52)
                .padding(.horizontal, 8)
                .padding(.bottom, 4)
            }
        }
        .background(RoundedRectangle(cornerRadius: 22).fill(Pal.paper))
        .overlay(RoundedRectangle(cornerRadius: 22).strokeBorder(Pal.border, lineWidth: 1))
        .clipShape(RoundedRectangle(cornerRadius: 22))
        .shadow(color: .black.opacity(0.14), radius: 12, y: 4)
    }

    private func row(_ entry: MenuEntry) -> some View {
        Button {
            overlays.menu = nil
            entry.run()
        } label: {
            HStack(spacing: 0) {
                if let icon = entry.icon {
                    Icon(name: icon, size: 21, tint: entry.danger ? Pal.danger : Pal.ink).padding(.trailing, 14)
                } else if indent {
                    Color.clear.frame(width: 21, height: 1).padding(.trailing, 14)
                }
                Text(entry.label)
                    .font(.pen(15, entry.chosen))
                    .foregroundStyle(entry.danger ? Pal.danger : entry.chosen ? Pal.accent : Pal.ink)
                    .lineLimit(1)
                Spacer(minLength: 8)
                if entry.chosen { Icon(name: "ic_check", size: 20, tint: Pal.accent) }
                if let on = entry.checked {
                    Toggle("", isOn: .constant(on)).toggleStyle(.switch).labelsHidden().controlSize(.small).allowsHitTesting(false)
                }
                if entry.more { Icon(name: "ic_chevron_right", size: 18, tint: Pal.quiet) }
            }
            .padding(.leading, 20)
            .padding(.trailing, 16)
            .frame(height: 46)
            .contentShape(Rectangle())
        }
        .buttonStyle(RowStyle(radius: 0))
        .disabled(!entry.enabled)
        .opacity(entry.enabled ? 1 : 0.4)
    }
}

struct DialogCard: View {
    let spec: DialogSpec
    let window: CGSize
    @Environment(Overlays.self) private var overlays

    var body: some View {
        ZStack {
            Color.black.opacity(0.18)
                .onTapGesture { if spec.dismissable { overlays.dialog = nil } }
            VStack(alignment: .leading, spacing: 0) {
                if let title = spec.title {
                    Text(title).font(.pen(17, true)).foregroundStyle(Pal.ink)
                        .padding(.horizontal, 24).padding(.top, 24).padding(.bottom, 12)
                }
                if let message = spec.message {
                    Text(message).font(.pen(14)).foregroundStyle(Pal.muted).lineSpacing(4)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(.horizontal, 24).padding(.bottom, 16)
                }
                if let content = spec.content { content }
                if !spec.buttons.isEmpty {
                    HStack(spacing: 0) {
                        ForEach(Array(spec.buttons.enumerated()), id: \.offset) { index, button in
                            if index > 0 { Rectangle().fill(Pal.ink.opacity(0.23)).frame(width: 1, height: 16) }
                            Button {
                                if !button.keepOpen { overlays.dialog = nil }
                                button.run()
                            } label: {
                                Text(button.label).font(.pen(spec.buttons.count == 3 ? 16 : 17, true))
                                    .foregroundStyle(Pal.ink.opacity(button.enabled ? 1 : 0.4))
                                    .lineLimit(1)
                                    .frame(maxWidth: .infinity, minHeight: 36)
                                    .padding(.vertical, 4)
                                    .contentShape(Rectangle())
                            }
                            .buttonStyle(RowStyle(radius: 12))
                            .disabled(!button.enabled)
                        }
                    }
                    .padding(.horizontal, 24)
                    .padding(.top, 4)
                    .padding(.bottom, 20)
                }
            }
            .frame(width: min(spec.width, window.width - 20), alignment: .leading)
            .frame(maxHeight: max(200, window.height - 24))
            .background(RoundedRectangle(cornerRadius: 26).fill(Pal.paper))
            .clipShape(RoundedRectangle(cornerRadius: 26))
            .shadow(color: .black.opacity(0.16), radius: 10, y: 4)
        }
        .onExitCommand { if spec.dismissable { overlays.dialog = nil } }
    }
}

struct ChoiceRows: View {
    let options: [String]
    let chosen: Int
    let pick: (Int) -> Void

    var body: some View {
        VStack(spacing: 0) {
            ForEach(Array(options.enumerated()), id: \.offset) { index, label in
                Button { pick(index) } label: {
                    HStack(spacing: 14) {
                        RadioDot(on: index == chosen)
                        Text(label).font(.pen(17)).foregroundStyle(Pal.ink)
                        Spacer(minLength: 0)
                    }
                    .padding(.leading, 22).padding(.trailing, 24).padding(.vertical, 14)
                    .frame(minHeight: 48)
                    .contentShape(Rectangle())
                }
                .buttonStyle(RowStyle(radius: 0))
            }
        }
        .padding(.bottom, 16)
    }
}

struct RadioDot: View {
    let on: Bool
    var body: some View {
        ZStack {
            Circle().strokeBorder(on ? Pal.accent : Pal.quiet, lineWidth: 2)
            if on { Circle().fill(Pal.accent).frame(width: 10, height: 10) }
        }
        .frame(width: 20, height: 20)
    }
}
