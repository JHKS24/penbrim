import SwiftUI

enum SetTone { case ok, warn, danger, neutral }

struct SetHead<Action: View>: View {
    let title: String
    var sub: String? = nil
    @ViewBuilder var action: () -> Action

    var body: some View {
        HStack(alignment: .bottom, spacing: 12) {
            VStack(alignment: .leading, spacing: 3) {
                Text(title).font(.system(size: 15, weight: .semibold)).foregroundStyle(Pal.ink)
                if let sub {
                    Text(sub).font(.system(size: 13)).foregroundStyle(Pal.muted).fixedSize(horizontal: false, vertical: true)
                }
            }
            Spacer(minLength: 8)
            action()
        }
        .padding(.horizontal, 4)
        .accessibilityElement(children: .contain)
    }
}

extension SetHead where Action == EmptyView {
    init(title: String, sub: String? = nil) { self.init(title: title, sub: sub) { EmptyView() } }
}

struct SetGroup<Content: View>: View {
    @ViewBuilder var content: () -> Content

    var body: some View {
        VStack(spacing: 0) { content() }
            .frame(maxWidth: .infinity)
            .background(Pal.paper)
            .clipShape(RoundedRectangle(cornerRadius: 12))
            .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(Pal.border, lineWidth: 1))
    }
}

struct SetHairline: View {
    var body: some View { Rectangle().fill(Pal.borderSoft).frame(height: 1) }
}

struct SetRow<Extra: View, Trailing: View>: View {
    let title: String
    var desc: String? = nil
    var tag: (String, SetTone)? = nil
    var topAlign = false
    @ViewBuilder var extra: () -> Extra
    @ViewBuilder var trailing: () -> Trailing

    var body: some View {
        HStack(alignment: topAlign ? .top : .center, spacing: 12) {
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 8) {
                    Text(title).font(.system(size: 13.5, weight: .semibold)).foregroundStyle(Pal.ink)
                    if let tag { StatusTag(label: tag.0, tone: tag.1, small: true) }
                }
                if let desc, !desc.isEmpty {
                    Text(desc).font(.system(size: 12)).foregroundStyle(Pal.muted).lineSpacing(2)
                        .fixedSize(horizontal: false, vertical: true)
                }
                extra()
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            trailing()
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 12)
        .frame(minHeight: 52)
    }
}

extension SetRow where Extra == EmptyView {
    init(title: String, desc: String? = nil, tag: (String, SetTone)? = nil, topAlign: Bool = false,
         @ViewBuilder trailing: @escaping () -> Trailing) {
        self.init(title: title, desc: desc, tag: tag, topAlign: topAlign, extra: { EmptyView() }, trailing: trailing)
    }
}

extension SetRow where Extra == EmptyView, Trailing == EmptyView {
    init(title: String, desc: String? = nil, tag: (String, SetTone)? = nil) {
        self.init(title: title, desc: desc, tag: tag, extra: { EmptyView() }, trailing: { EmptyView() })
    }
}

struct SetSwitchRow: View {
    let title: String
    var desc: String? = nil
    @Binding var isOn: Bool

    var body: some View {
        SetRow(title: title, desc: desc) {
            Toggle(title, isOn: $isOn).toggleStyle(PenSwitchStyle()).labelsHidden()
        }
        .contentShape(Rectangle())
        .onTapGesture { isOn.toggle() }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(title)
        .accessibilityValue(isOn ? uiText("켬") : uiText("끔"))
        .accessibilityAddTraits(.isButton)
        .accessibilityAction { isOn.toggle() }
    }
}

struct PenSwitchStyle: ToggleStyle {
    func makeBody(configuration: Configuration) -> some View {
        Button { configuration.isOn.toggle() } label: {
            ZStack(alignment: configuration.isOn ? .trailing : .leading) {
                Capsule().fill(configuration.isOn ? Pal.accent : Pal.border)
                Circle().fill(Pal.paper).frame(width: 16, height: 16).padding(2)
                    .shadow(color: .black.opacity(0.18), radius: 1, y: 1)
            }
            .frame(width: 36, height: 20)
            .animation(Motion.easeOut, value: configuration.isOn)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(Text(verbatim: ""))
    }
}

struct StatusTag: View {
    let label: String
    let tone: SetTone
    var small = false

    private var colors: (fg: Color, bg: Color, dot: Color) {
        switch tone {
        case .ok: (Pal.ok, Pal.okBg, Pal.ok)
        case .warn: (Pal.warn, Pal.warnBg, Pal.warn)
        case .danger: (Pal.danger, Pal.dangerBg, Pal.danger)
        case .neutral: (Pal.muted, Pal.neutral, Pal.quiet)
        }
    }

    var body: some View {
        HStack(spacing: 5) {
            Circle().fill(colors.dot).frame(width: 6, height: 6)
            Text(label).font(.system(size: small ? 11 : 12, weight: .medium)).lineLimit(1)
        }
        .foregroundStyle(colors.fg)
        .padding(.horizontal, small ? 7 : 9)
        .frame(height: small ? 20 : 22)
        .background(Capsule().fill(colors.bg))
        .fixedSize()
    }
}

struct ProvBadge: View {
    let letters: String
    var local = false
    var size: CGFloat = 32

    var body: some View {
        Text(letters)
            .font(.system(size: size > 30 ? 12 : 11, weight: .bold))
            .foregroundStyle(local ? Pal.accent : Pal.ink)
            .frame(width: size, height: size)
            .background(RoundedRectangle(cornerRadius: 8).fill(local ? Pal.active : Pal.neutral))
            .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(local ? Pal.chosen : Pal.border, lineWidth: 1))
            .accessibilityHidden(true)
    }
}

struct SetRadioRow<Tag: View>: View {
    let title: String
    var desc: String? = nil
    let selected: Bool
    var spoken: String? = nil
    @ViewBuilder var tag: () -> Tag
    let choose: () -> Void

    var body: some View {
        Button(action: choose) {
            HStack(alignment: .top, spacing: 12) {
                ZStack {
                    Circle().strokeBorder(selected ? Pal.accent : Pal.quiet, lineWidth: 1.8).frame(width: 18, height: 18)
                    if selected { Circle().fill(Pal.accent).frame(width: 9, height: 9) }
                }
                .padding(.top, 1)
                VStack(alignment: .leading, spacing: 2) {
                    HStack(spacing: 8) {
                        Text(title).font(.system(size: 13.5, weight: .semibold)).foregroundStyle(Pal.ink)
                        tag()
                    }
                    if let desc {
                        Text(desc).font(.system(size: 12)).foregroundStyle(Pal.muted).lineSpacing(2)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
            .background(selected ? Pal.bg : .clear)
            .contentShape(Rectangle())
        }
        .buttonStyle(RowStyle(radius: 0))
        .accessibilityLabel((spoken ?? title) + (selected ? uiText(", 선택됨") : ""))
    }
}

extension SetRadioRow where Tag == EmptyView {
    init(title: String, desc: String? = nil, selected: Bool, spoken: String? = nil, choose: @escaping () -> Void) {
        self.init(title: title, desc: desc, selected: selected, spoken: spoken, tag: { EmptyView() }, choose: choose)
    }
}

struct SetSegments: View {
    let labels: [String]
    let selected: Int
    var spoken: (String) -> String = { $0 }
    let choose: (Int) -> Void

    var body: some View {
        HStack(spacing: 2) {
            ForEach(Array(labels.enumerated()), id: \.offset) { i, label in
                Button { choose(i) } label: {
                    Text(label).font(.system(size: 12, weight: i == selected ? .semibold : .regular))
                        .foregroundStyle(i == selected ? Pal.accent : Pal.muted)
                        .padding(.horizontal, 10)
                        .frame(height: 26)
                        .background(RoundedRectangle(cornerRadius: 7).fill(i == selected ? Pal.paper : .clear))
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(spoken(label) + (i == selected ? uiText(", 선택됨") : ""))
            }
        }
        .padding(2)
        .background(RoundedRectangle(cornerRadius: 9).fill(Pal.neutral))
        .fixedSize()
    }
}

struct KVRow: View {
    let key: String
    let value: String
    var mono = false

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 12) {
            Text(key).font(.system(size: 13)).foregroundStyle(Pal.muted)
            Spacer(minLength: 8)
            Text(value).font(mono ? .system(size: 12.5, design: .monospaced) : .system(size: 13, weight: .medium))
                .foregroundStyle(Pal.ink).multilineTextAlignment(.trailing).textSelection(.enabled)
        }
    }
}

struct SetBanner<Content: View>: View {
    var tone: SetTone? = nil
    var title: String? = nil
    var desc: String? = nil
    @ViewBuilder var content: () -> Content

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            if let title {
                Text(title).font(.system(size: 13.5, weight: .semibold))
                    .foregroundStyle(tone == .warn ? Pal.warn : tone == .danger ? Pal.danger : Pal.ink)
            }
            if let desc {
                Text(desc).font(.system(size: 12.5)).foregroundStyle(Pal.muted).lineSpacing(2).fixedSize(horizontal: false, vertical: true)
            }
            content()
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 12).fill(tone == .warn ? Pal.warnBg : tone == .danger ? Pal.dangerBg : Pal.paper))
        .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(tone == .warn ? Pal.warnBorder : tone == .danger ? Pal.dangerBorder : Pal.border, lineWidth: 1))
    }
}

struct SetFootnote: View {
    let text: String
    var body: some View {
        Text(text).font(.system(size: 12)).foregroundStyle(Pal.quiet).lineSpacing(2)
            .fixedSize(horizontal: false, vertical: true).padding(.horizontal, 4)
    }
}

struct SetLabel: View {
    let text: String
    var body: some View { Text(text).font(.system(size: 12, weight: .semibold)).foregroundStyle(Pal.muted) }
}

struct SetFieldLook: ViewModifier {
    var mono = false
    @FocusState private var focused: Bool
    func body(content: Content) -> some View {
        content
            .textFieldStyle(.plain)
            .font(mono ? .system(size: 12.5, design: .monospaced) : .system(size: 13))
            .focused($focused)
            .padding(.horizontal, 10)
            .frame(height: 32)
            .background(RoundedRectangle(cornerRadius: 8).fill(Pal.paper))
            .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(focused ? Pal.accent : Pal.border, lineWidth: 1))
    }
}

extension View {
    func setField(mono: Bool = false) -> some View { modifier(SetFieldLook(mono: mono)) }
}

struct SetButton: View {
    let label: String
    var icon: String? = nil
    var style: PenButton.Style = .outline
    var spoken: String? = nil
    let action: () -> Void

    var body: some View {
        PenButton(label: label, icon: icon, style: style, size: 12.5, height: 30, action: action)
            .fixedSize()
            .accessibilityLabel(spoken ?? label)
    }
}

struct ModelPreview: View {
    let models: [AIModelRow]
    var limit = 8

    var body: some View {
        if !models.isEmpty {
            VStack(alignment: .leading, spacing: 6) {
            Text(uiText("불러온 모델 (%@개)", "\(models.count)")).font(.system(size: 12, weight: .semibold)).foregroundStyle(Pal.muted)
            VStack(spacing: 0) {
                ForEach(Array(models.prefix(limit).enumerated()), id: \.offset) { i, m in
                    if i > 0 { SetHairline() }
                    HStack(spacing: 8) {
                        VStack(alignment: .leading, spacing: 1) {
                            Text(m.label.components(separatedBy: "  (").first ?? m.label).font(.system(size: 12.5, weight: .medium))
                                .foregroundStyle(Pal.ink).lineLimit(1)
                            if m.label != m.id {
                                Text(m.id).font(.system(size: 11, design: .monospaced)).foregroundStyle(Pal.quiet).lineLimit(1)
                            }
                        }
                        Spacer(minLength: 6)
                        Text(abilities(m)).font(.system(size: 11.5)).foregroundStyle(Pal.quiet)
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 7)
                }
                if models.count > limit {
                    SetHairline()
                    Text(uiText("그 밖에 %@개", "\(models.count - limit)")).font(.system(size: 11.5)).foregroundStyle(Pal.quiet)
                        .frame(maxWidth: .infinity, alignment: .leading).padding(.horizontal, 12).padding(.vertical, 7)
                }
            }
            .background(RoundedRectangle(cornerRadius: 10).fill(Pal.paper))
            .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(Pal.border, lineWidth: 1))
            }
        }
    }

    private func abilities(_ m: AIModelRow) -> String {
        [m.imageInput == true ? uiText("이미지") : m.imageInput == false ? uiText("글만") : nil, m.webSearch == true ? uiText("웹 검색") : nil]
            .compactMap { $0 }.joined(separator: ", ")
    }
}
