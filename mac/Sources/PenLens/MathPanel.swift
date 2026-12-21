import AppKit
import PenLensSync
import SwiftUI

struct MathHere {
    let block: String
    let range: NSRange
    let tex: String
    let display: Bool
}

@MainActor
enum MathStore {
    static let catalog: MathCatalog.Catalog = MathCatalog.load()
    static let formulas: MathFormulas = {
        let folder = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appending(path: Bundle.main.bundleIdentifier ?? AIEnvironment.serviceName)
        ErrorLog.attempt("math.folder") { try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true) }
        return MathFormulas(file: folder.appending(path: "MathFormulas.json"))
    }()
    static var korean: Bool { InterfaceLanguage.shared.locale.language.languageCode?.identifier != "en" }
    static func name(_ ko: String, _ en: String) -> String { korean ? ko : en }
}

@MainActor @Observable
final class CursorText {
    var text: String
    @ObservationIgnored weak var view: NSTextView?
    init(_ text: String) { self.text = text }

    func put(_ piece: String, caret: Int? = nil) {
        guard let view, !piece.isEmpty else { text += piece; return }
        let range = view.selectedRange()
        let ns = view.string as NSString
        var typed = piece
        if piece.hasPrefix("\\"), piece.last?.isLetter == true, NSMaxRange(range) < ns.length,
           let next = UnicodeScalar(ns.character(at: NSMaxRange(range))), CharacterSet.letters.contains(next) { typed += " " }
        view.window?.makeFirstResponder(view)
        view.insertText(typed, replacementRange: range)
        view.setSelectedRange(NSRange(location: range.location + (caret ?? (piece as NSString).length), length: 0))
        text = view.string
    }

    func replaceAll(_ value: String) {
        guard let view else { text = value; return }
        view.window?.makeFirstResponder(view)
        view.insertText(value, replacementRange: NSRange(location: 0, length: (view.string as NSString).length))
        text = view.string
    }

    @discardableResult
    func nextSlot() -> Bool {
        guard let view, let regex = try? NSRegularExpression(pattern: #"(?<!\\)\{\}"#) else { return false }
        let slots = regex.matches(in: view.string, range: NSRange(location: 0, length: (view.string as NSString).length))
            .map { $0.range.location + 1 }
        guard let first = slots.first else { return false }
        let at = NSMaxRange(view.selectedRange())
        view.window?.makeFirstResponder(view)
        view.setSelectedRange(NSRange(location: slots.first { $0 > at } ?? first, length: 0))
        return true
    }

    func backspace() {
        guard let view else { if !text.isEmpty { text.removeLast() }; return }
        view.window?.makeFirstResponder(view)
        view.deleteBackward(nil)
        text = view.string
    }
}

struct CursorField: NSViewRepresentable {
    let model: CursorText
    var font: NSFont
    var alignment: NSTextAlignment = .left
    var onReturn: (() -> Void)? = nil
    var onEscape: (() -> Void)? = nil
    var onTab: (() -> Bool)? = nil
    var onInsert: ((String) -> Bool)? = nil
    var label: String

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeNSView(context: Context) -> NSScrollView {
        let scroll = NSTextView.scrollableTextView()
        let view = scroll.documentView as! NSTextView
        view.font = font
        view.alignment = alignment
        view.isRichText = false
        view.allowsUndo = true
        view.isAutomaticQuoteSubstitutionEnabled = false
        view.isAutomaticDashSubstitutionEnabled = false
        view.isAutomaticTextReplacementEnabled = false
        view.isContinuousSpellCheckingEnabled = false
        view.textColor = NSColor.pen(0xFF1F_2330, 0xFFE3_E6EC)
        view.insertionPointColor = NSColor.pen(0xFF36_4D9B, 0xFF93_A8F2)
        view.drawsBackground = false
        view.textContainerInset = NSSize(width: 8, height: 8)
        view.setAccessibilityLabel(label)
        view.string = model.text
        view.delegate = context.coordinator
        scroll.drawsBackground = false
        scroll.hasVerticalScroller = true
        scroll.autohidesScrollers = true
        model.view = view
        DispatchQueue.main.async { view.window?.makeFirstResponder(view); view.setSelectedRange(NSRange(location: (view.string as NSString).length, length: 0)) }
        return scroll
    }

    func updateNSView(_ scroll: NSScrollView, context: Context) {
        context.coordinator.parent = self
        guard let view = scroll.documentView as? NSTextView else { return }
        if view.string != model.text { view.string = model.text }
    }

    final class Coordinator: NSObject, NSTextViewDelegate {
        var parent: CursorField
        init(_ parent: CursorField) { self.parent = parent }

        func textDidChange(_ notification: Notification) {
            guard let view = notification.object as? NSTextView else { return }
            let value = view.string
            MainActor.assumeIsolated { parent.model.text = value }
        }

        func textView(_ textView: NSTextView, shouldChangeTextIn range: NSRange, replacementString text: String?) -> Bool {
            guard let text, !text.isEmpty, let run = parent.onInsert else { return true }
            if textView.undoManager?.isUndoing == true || textView.undoManager?.isRedoing == true { return true }
            return !MainActor.assumeIsolated { run(text) }
        }

        func textView(_ textView: NSTextView, doCommandBy selector: Selector) -> Bool {
            if selector == #selector(NSResponder.insertNewline(_:)), let run = parent.onReturn { MainActor.assumeIsolated { run() }; return true }
            if selector == #selector(NSResponder.cancelOperation(_:)), let run = parent.onEscape { MainActor.assumeIsolated { run() }; return true }
            if selector == #selector(NSResponder.insertTab(_:)), let run = parent.onTab {
                if !MainActor.assumeIsolated({ run() }) { textView.window?.selectNextKeyView(nil) }
                return true
            }
            return false
        }
    }
}

struct MathPreview: View {
    let tex: String
    var display = false
    var small = false
    @Environment(\.colorScheme) private var scheme

    private var size: CGFloat { small ? 15 : 28 }
    private var pad: CGFloat { small ? 2 : 14 }

    var body: some View {
        let clean = tex.trimmingCharacters(in: .whitespacesAndNewlines)
        let ink: UInt32 = scheme == .dark ? 0xFFE3_E6EC : 0xFF1F_2330
        let color = CGColor(red: CGFloat((ink >> 16) & 0xFF) / 255, green: CGFloat((ink >> 8) & 0xFF) / 255, blue: CGFloat(ink & 0xFF) / 255, alpha: 1)
        if !clean.isEmpty, let built = MathDraw.build(MathCatalog.showSlots(clean), size: size, color: color, display: display) {
            let height = built.ascent + built.descent
            Canvas { context, area in
                let s = min(1, (area.width - 2 * pad) / max(1, built.width))
                let x = small ? pad : (area.width - built.width * s) / 2
                let top = (area.height - height * s) / 2
                context.withCGContext { c in MathDraw.draw(built, in: c, x: x, baseline: top + built.ascent * s, scale: s) }
            }
            .frame(maxWidth: .infinity, minHeight: small ? height + 2 * pad : max(72, height + 2 * pad), maxHeight: height + 2 * pad + (small ? 0 : 8))
            .accessibilityElement().accessibilityLabel(clean)
        } else if !(clean.isEmpty && small) {
            Text(uiText(clean.isEmpty ? "기호나 틀을 누르거나 TeX을 적으면 여기에 보여요." : "읽을 수 없는 수식이에요. 괄호와 명령 이름을 확인해 주세요."))
                .font(.pen(13)).foregroundStyle(clean.isEmpty ? Pal.quiet : Pal.danger)
                .multilineTextAlignment(small ? .leading : .center)
                .frame(maxWidth: .infinity, minHeight: small ? 0 : 72, alignment: small ? .leading : .center)
                .padding(.horizontal, pad)
        }
    }
}

@MainActor @Observable
final class MathEditModel {
    let source: CursorText
    var display: Bool
    var tab = 0
    var group = 0
    var query = ""
    var naming: String?
    var renaming: String?
    var renameText = ""
    var problem = false
    var mineVersion = 0

    init(here: MathHere?) {
        source = CursorText(here?.tex ?? "")
        display = here?.display ?? false
    }
}

struct MathEditor: View {
    @Bindable var model: MathEditModel
    let close: () -> Void
    let insert: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            MathPreview(tex: model.source.text, display: model.display)
                .background(RoundedRectangle(cornerRadius: 14).fill(Pal.neutral))
            CursorField(model: model.source, font: .monospacedSystemFont(ofSize: 14, weight: .regular), onEscape: close,
                        onTab: { model.source.nextSlot() }, label: uiText("수식 TeX"))
                .frame(height: 70)
                .background(RoundedRectangle(cornerRadius: 12).fill(Pal.paper))
                .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(model.problem ? Pal.danger : Pal.border, lineWidth: 1))
                .overlay(alignment: .topLeading) {
                    if model.source.text.isEmpty {
                        Text(uiText("TeX으로 적거나 아래에서 골라요. 예: \\frac{a}{b}")).font(.system(size: 14, design: .monospaced))
                            .foregroundStyle(Pal.quiet).padding(.horizontal, 13).padding(.vertical, 8).allowsHitTesting(false)
                    }
                }
                .onChange(of: model.source.text) { model.problem = false }
            HStack(spacing: 6) {
                chip(uiText("글줄 안에"), on: !model.display) { model.display = false }
                chip(uiText("가운데 한 줄"), on: model.display) { model.display = true }
                if model.source.text.contains("{}") {
                    PenButton(label: uiText("다음 칸"), icon: "ic_chevron_right", size: 13, height: 34) { model.source.nextSlot() }
                        .help(uiText("다음 칸") + " (Tab)")
                }
                Spacer()
                if let name = model.naming {
                    TextField("", text: Binding(get: { name }, set: { model.naming = $0 }), prompt: Text(uiText("수식 이름")).foregroundStyle(Pal.quiet))
                        .textFieldStyle(.plain).font(.pen(14)).padding(.horizontal, 10).frame(width: 200, height: 34)
                        .background(RoundedRectangle(cornerRadius: 10).fill(Pal.neutral))
                        .onSubmit(save)
                    PenButton(label: uiText("c.save"), style: .primary, size: 13, height: 34, action: save)
                    PenButton(label: uiText("c.cancel"), size: 13, height: 34) { model.naming = nil }
                } else {
                    PenButton(label: uiText("내 수식에 저장"), icon: "ic_bookmark", size: 13, height: 34) {
                        if model.source.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { model.problem = true } else { model.naming = "" }
                    }
                }
            }
            tabs
            Rectangle().fill(Pal.border).frame(height: 1)
            Group {
                switch model.tab {
                case 0: symbols
                case 1: templates
                case 2: library
                default: mine
                }
            }
            .frame(minHeight: 120, maxHeight: 300)
        }
        .padding(.horizontal, 24).padding(.bottom, 8)
        .background { Button("", action: insert).keyboardShortcut(.return, modifiers: .command).opacity(0).allowsHitTesting(false) }
    }

    private func save() {
        let name = (model.naming ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let tex = model.source.text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty, !tex.isEmpty else { return }
        _ = MathStore.formulas.save(name: name, tex: tex)
        model.naming = nil
        model.mineVersion &+= 1
    }

    private func chip(_ label: String, on: Bool, run: @escaping () -> Void) -> some View {
        Button(action: run) {
            Text(label).font(.pen(13, true)).foregroundStyle(on ? Pal.accent : Pal.ink)
                .padding(.horizontal, 12).frame(height: 32)
                .background(Capsule().fill(on ? Pal.active : Pal.paper))
                .overlay(Capsule().strokeBorder(on ? Pal.accent.opacity(0.35) : Pal.border, lineWidth: 1))
                .contentShape(Capsule())
        }
        .buttonStyle(PressStyle(radius: 16))
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    private var tabs: some View {
        HStack(spacing: 0) {
            ForEach(Array([uiText("기호"), uiText("틀"), uiText("수식 모음"), uiText("내 수식")].enumerated()), id: \.offset) { index, label in
                Button { model.tab = index } label: {
                    Text(label).font(.pen(14, true)).foregroundStyle(model.tab == index ? Pal.accent : Pal.muted)
                        .padding(.horizontal, 14).frame(height: 36)
                        .overlay(alignment: .bottom) { Rectangle().fill(model.tab == index ? Pal.accent : .clear).frame(height: 2) }
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(model.tab == index ? .isSelected : [])
            }
        }
    }

    private func missing() -> some View {
        Text(uiText("수식 목록을 읽지 못했어요.")).font(.pen(14)).foregroundStyle(Pal.muted).frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    @ViewBuilder private var symbols: some View {
        let groups = MathStore.catalog.symbols
        if groups.isEmpty { missing() } else {
            let group = groups[min(model.group, groups.count - 1)]
            VStack(alignment: .leading, spacing: 8) {
                ScrollView(.horizontal) {
                    HStack(spacing: 6) {
                        ForEach(Array(groups.enumerated()), id: \.offset) { index, g in
                            chip(MathStore.name(g.ko, g.en), on: index == model.group) { model.group = index }
                        }
                    }
                }
                .scrollIndicators(.never)
                ScrollView {
                    LazyVGrid(columns: Array(repeating: GridItem(.fixed(52), spacing: 4), count: 10), spacing: 4) {
                        ForEach(Array(group.items.enumerated()), id: \.offset) { _, s in
                            Button { model.source.put(s.tex) } label: {
                                Text(s.glyph).font(.system(size: 19)).foregroundStyle(Pal.ink)
                                    .frame(width: 52, height: 44).contentShape(Rectangle())
                            }
                            .buttonStyle(PressStyle(radius: 10))
                            .help(MathStore.name(s.ko, s.en) + "  " + s.tex)
                            .accessibilityLabel(MathStore.name(s.ko, s.en))
                        }
                    }
                }
                .id(group.id)
            }
        }
    }

    @ViewBuilder private var templates: some View {
        let all = MathStore.catalog.templates
        if all.isEmpty { missing() } else {
            ScrollView {
                LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 6), count: 4), spacing: 6) {
                    ForEach(Array(all.enumerated()), id: \.offset) { _, t in
                        Button { model.source.put(t.tex, caret: t.caret) } label: {
                            VStack(spacing: 2) {
                                Text(t.glyph).font(.system(size: 17)).foregroundStyle(Pal.ink).lineLimit(1)
                                Text(MathStore.name(t.ko, t.en)).font(.pen(11)).foregroundStyle(Pal.muted).lineLimit(1)
                            }
                            .frame(maxWidth: .infinity).frame(height: 58)
                            .background(RoundedRectangle(cornerRadius: 12).fill(Pal.paper))
                            .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(Pal.borderSoft, lineWidth: 1))
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(PressStyle(radius: 12))
                        .help(t.tex)
                    }
                }
                .padding(2)
            }
        }
    }

    @ViewBuilder private var library: some View {
        let groups = MathStore.catalog.formulas
        if groups.isEmpty { missing() } else {
            VStack(spacing: 6) {
                HStack(spacing: 8) {
                    Icon(name: "ic_search", size: 16, tint: Pal.muted)
                    TextField("", text: $model.query, prompt: Text(uiText("이름이나 TeX으로 찾기")).foregroundStyle(Pal.quiet))
                        .textFieldStyle(.plain).font(.pen(14))
                }
                .padding(.horizontal, 12).frame(height: 36)
                .background(Capsule().fill(Pal.neutral))
                let query = model.query.trimmingCharacters(in: .whitespaces)
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 0) {
                        if query.isEmpty {
                            ForEach(groups, id: \.id) { g in
                                header(MathStore.name(g.ko, g.en))
                                ForEach(g.items, id: \.id) { f in
                                    formulaRow(MathStore.name(f.ko, f.en), f.tex) { model.source.put(f.tex) }
                                }
                            }
                        } else {
                            let found = MathCatalog.search(MathStore.catalog, query: query)
                            if found.isEmpty { empty(uiText("찾는 수식이 없어요.")) }
                            ForEach(found, id: \.id) { f in
                                formulaRow(MathStore.name(f.ko, f.en), f.tex) { model.source.put(f.tex) }
                            }
                        }
                    }
                }
            }
        }
    }

    @ViewBuilder private var mine: some View {
        let _ = model.mineVersion
        let saved = MathStore.formulas.saved()
        let recent = MathStore.formulas.recent()
        if saved.isEmpty && recent.isEmpty { empty(uiText("저장하거나 넣은 수식이 여기에 모여요.")) } else {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 0) {
                    if !saved.isEmpty { header(uiText("저장한 수식")) }
                    ForEach(saved, id: \.id) { item in
                        if model.renaming == item.id {
                            HStack(spacing: 6) {
                                TextField("", text: $model.renameText).textFieldStyle(.plain).font(.pen(14))
                                    .padding(.horizontal, 10).frame(height: 34).background(RoundedRectangle(cornerRadius: 10).fill(Pal.neutral))
                                    .onSubmit { rename(item.id) }
                                PenButton(label: uiText("c.save"), style: .primary, size: 13, height: 34) { rename(item.id) }
                                PenButton(label: uiText("c.cancel"), size: 13, height: 34) { model.renaming = nil }
                            }
                            .padding(.vertical, 6)
                        } else {
                            formulaRow(item.name, item.tex) { model.source.replaceAll(item.tex) }
                                .contextMenu {
                                    Button(uiText("이름 바꾸기")) { model.renameText = item.name; model.renaming = item.id }
                                    Button(uiText("지우기"), role: .destructive) { MathStore.formulas.remove(id: item.id); model.mineVersion &+= 1 }
                                }
                        }
                    }
                    if !recent.isEmpty { header(uiText("최근에 넣은 수식")) }
                    ForEach(recent, id: \.self) { tex in
                        formulaRow(nil, tex) { model.source.replaceAll(tex) }
                    }
                }
            }
        }
    }

    private func rename(_ id: String) {
        let name = model.renameText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty else { return }
        MathStore.formulas.rename(id: id, name: name)
        model.renaming = nil
        model.mineVersion &+= 1
    }

    private func header(_ text: String) -> some View {
        Text(text).font(.pen(12, true)).foregroundStyle(Pal.muted).padding(.horizontal, 4).padding(.top, 10).padding(.bottom, 4)
    }

    private func empty(_ text: String) -> some View {
        Text(text).font(.pen(14)).foregroundStyle(Pal.muted).frame(maxWidth: .infinity, minHeight: 120)
    }

    private func formulaRow(_ name: String?, _ tex: String, run: @escaping () -> Void) -> some View {
        Button(action: run) {
            VStack(alignment: .leading, spacing: 4) {
                if let name, !name.isEmpty { Text(name).font(.pen(13)).foregroundStyle(Pal.ink) }
                MathPreview(tex: tex, small: true)
            }
            .padding(.horizontal, 10).padding(.vertical, 8)
            .frame(maxWidth: .infinity, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(RowStyle(radius: 10))
        .help(tex)
    }
}

@MainActor @Observable
final class CalculatorModel {
    struct Entry: Identifiable {
        let id: Int
        let expression, value: String
    }
    static var history: [Entry] = []
    private static var made = 0
    static var ans: Double?

    let expression = CursorText("")
    var degrees = UserDefaults.standard.object(forKey: "calculatorDegrees") as? Bool ?? true {
        didSet { UserDefaults.standard.set(degrees, forKey: "calculatorDegrees") }
    }
    var shown: [Entry] = CalculatorModel.history
    var problem: String?
    var settled = false
    var last: (sum: String, value: String)?

    var result: Calculator.Result { Calculator.evaluate(expression.text, degrees: degrees, ans: Self.ans) }

    static func message(_ error: Calculator.Error) -> String {
        switch error {
        case .empty: uiText("계산할 식을 적어 주세요.")
        case .syntax: uiText("식을 읽을 수 없어요. 괄호와 연산자를 확인해 주세요.")
        case .domain: uiText("이 값에서는 정의되지 않아요.")
        case .overflow: uiText("값이 너무 커요.")
        case .divideByZero: uiText("0으로 나눌 수 없어요.")
        }
    }

    private static let continuing: Set<Character> = ["+", "−", "-", "×", "*", "÷", "/", "^", "²", "!", "%", "E"]
    @ObservationIgnored private var busy = false

    func type(_ piece: String) {
        busy = true
        defer { busy = false }
        if settled {
            settled = false
            expression.replaceAll(piece.first.map(Self.continuing.contains) == true ? "Ans" : "")
        }
        expression.put(piece)
    }

    static func spelled(_ sum: String, ans: Double?) -> String {
        guard let ans else { return sum }
        let number = Calculator.format(ans)
        return sum.replacingOccurrences(of: "ans", with: ans < 0 ? "(\(number))" : number, options: .caseInsensitive)
    }

    func typed(_ piece: String) -> Bool {
        guard settled, !busy else { return false }
        type(piece)
        return true
    }

    func equals() {
        let r = result
        guard let value = r.value else { problem = r.error.map(Self.message); return }
        let text = Calculator.format(value)
        let sum = expression.text.trimmingCharacters(in: .whitespaces)
        last = (Self.spelled(sum, ans: Self.ans), text)
        Self.ans = value
        Self.made += 1
        Self.history.insert(Entry(id: Self.made, expression: expression.text.trimmingCharacters(in: .whitespaces), value: text), at: 0)
        if Self.history.count > 30 { Self.history.removeLast() }
        shown = Self.history
        settled = true
    }
}

struct CalculatorPanel: View {
    @Bindable var model: CalculatorModel
    let close: () -> Void

    private static let keys: [[(String, String?)]] = [
        [("sin", "sin("), ("cos", "cos("), ("tan", "tan("), ("ln", "ln("), ("log", "log("), ("√", "√")],
        [("sin⁻¹", "asin("), ("cos⁻¹", "acos("), ("tan⁻¹", "atan("), ("x²", "²"), ("xʸ", "^"), ("n!", "!")],
        [("(", "("), (")", ")"), ("π", "π"), ("e", "e"), ("nCr", "nCr("), (",", ",")],
        [("7", "7"), ("8", "8"), ("9", "9"), ("÷", "÷"), ("⌫", nil), ("AC", nil)],
        [("4", "4"), ("5", "5"), ("6", "6"), ("×", "×"), ("%", "%"), ("Ans", "Ans")],
        [("1", "1"), ("2", "2"), ("3", "3"), ("−", "−"), ("EXP", "E"), ("abs", "abs(")],
        [("0", "0"), (".", "."), ("DEG", nil), ("+", "+"), ("=", nil)],
    ]

    var body: some View {
        HStack(alignment: .top, spacing: 14) {
            VStack(spacing: 6) {
                CursorField(model: model.expression, font: .systemFont(ofSize: 22), alignment: .right,
                            onReturn: { model.equals() }, onEscape: close, onInsert: { model.typed($0) }, label: uiText("계산할 식"))
                    .frame(height: 50)
                    .background(RoundedRectangle(cornerRadius: 12).fill(Pal.neutral))
                    .onChange(of: model.expression.text) { model.problem = nil; model.settled = false }
                    .onChange(of: model.degrees) { model.problem = nil; model.settled = false }
                answer
                VStack(spacing: 4) {
                    ForEach(Array(Self.keys.enumerated()), id: \.offset) { _, line in
                        HStack(spacing: 4) {
                            ForEach(Array(line.enumerated()), id: \.offset) { _, key in
                                keyButton(key.0, key.1).frame(maxWidth: key.0 == "=" ? .infinity : nil)
                            }
                        }
                    }
                }
            }
            .frame(width: 400)
            VStack(alignment: .leading, spacing: 4) {
                Text(uiText("기록")).font(.pen(12, true)).foregroundStyle(Pal.muted).padding(.horizontal, 8)
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 0) {
                        if model.shown.isEmpty {
                            Text(uiText("계산한 결과가 여기에 남아요.")).font(.pen(13)).foregroundStyle(Pal.quiet).padding(8)
                        }
                        ForEach(model.shown) { entry in
                            Button { model.expression.put(entry.value) } label: {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(entry.expression).font(.pen(12)).foregroundStyle(Pal.muted).lineLimit(1).truncationMode(.head)
                                    Text("= " + entry.value).font(.pen(15, true)).foregroundStyle(Pal.ink).lineLimit(1)
                                }
                                .padding(8).frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
                            }
                            .buttonStyle(RowStyle(radius: 8))
                        }
                    }
                }
                .frame(height: 380)
            }
            .frame(maxWidth: .infinity)
        }
        .padding(.horizontal, 24).padding(.bottom, 8)
    }

    @ViewBuilder private var answer: some View {
        let r = model.result
        Group {
            if let problem = model.problem {
                Text(problem).foregroundStyle(Pal.danger)
            } else if model.settled, let last = model.last {
                Text("= " + last.value).foregroundStyle(Pal.accent)
            } else if let value = r.value {
                Text("= " + Calculator.format(value)).foregroundStyle(Pal.muted)
            } else {
                Text(" ")
            }
        }
        .font(.pen(16, model.settled)).lineLimit(1)
        .frame(maxWidth: .infinity, alignment: .trailing).padding(.horizontal, 12).frame(height: 26)
    }

    private func keyButton(_ face: String, _ typed: String?) -> some View {
        let digit = face.count == 1 && (face.first!.isNumber || face == ".")
        let label = face == "DEG" ? (model.degrees ? "DEG" : "RAD") : face
        return Button {
            switch face {
            case "⌫": model.expression.backspace()
            case "AC": model.expression.replaceAll("")
            case "=": model.equals()
            case "DEG": model.degrees.toggle()
            default: model.type(typed ?? face)
            }
        } label: {
            Text(label).font(.pen(digit ? 17 : 14, true)).foregroundStyle(face == "=" ? Pal.paper : Pal.ink)
                .frame(minWidth: 62, maxWidth: .infinity).frame(height: 42)
                .background(RoundedRectangle(cornerRadius: 12).fill(face == "=" ? Pal.accent : digit ? Pal.neutral : Pal.paper))
                .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(face == "=" || digit ? .clear : Pal.border, lineWidth: 1))
                .contentShape(Rectangle())
        }
        .buttonStyle(PressStyle(radius: 12, gives: true))
        .help(face == "⌫" ? uiText("한 글자 지우기") : face == "AC" ? uiText("모두 지우기") : face == "DEG" ? uiText("각도 단위 %@", label) : face)
        .accessibilityLabel(face == "⌫" ? uiText("한 글자 지우기") : face == "AC" ? uiText("모두 지우기") : face == "DEG" ? uiText("각도 단위 %@", label) : face)
    }
}
