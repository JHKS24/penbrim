import AppKit
import PenLensSync
import SwiftUI

enum SettingsTab: String, CaseIterable, Identifiable {
    case ai, roles, cost, sync, display, advanced
    var id: String { rawValue }

    var label: String {
        switch self {
        case .ai: uiText("AI 연결")
        case .roles: uiText("기능별 모델")
        case .cost: uiText("API 비용 추산")
        case .sync: uiText("백업 및 동기화")
        case .display: uiText("화면")
        case .advanced: uiText("고급 설정")
        }
    }

    var icon: String {
        switch self {
        case .ai: "ic_sparkles"
        case .roles: "ic_settings2"
        case .cost: "ic_coins"
        case .sync: "ic_cloud"
        case .display: "ic_monitor"
        case .advanced: "ic_settings"
        }
    }
}

struct SettingsWindow: View {
    @Environment(AppModel.self) private var model
    @Environment(AIModel.self) private var ai
    @AppStorage("settings-tab") private var tabName = SettingsTab.ai.rawValue

    private var tab: SettingsTab { SettingsTab(rawValue: tabName) ?? .ai }

    var body: some View {
        HStack(spacing: 0) {
            rail
            Rectangle().fill(Pal.border).frame(width: 1)
            VStack(spacing: 0) {
                HStack {
                    Text(tab.label).font(.system(size: 16, weight: .semibold)).foregroundStyle(Pal.ink)
                        .accessibilityAddTraits(.isHeader)
                    Spacer()
                }
                .padding(.horizontal, 24)
                .frame(height: 52)
                .background(Pal.paper)
                .overlay(alignment: .bottom) { Rectangle().fill(Pal.border).frame(height: 1) }
                ScrollView {
                    VStack(alignment: .leading, spacing: 22) { page }
                        .frame(maxWidth: 760, alignment: .leading)
                        .padding(.horizontal, 24).padding(.top, 20).padding(.bottom, 32)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                .id(tab)
            }
            .background(Pal.bg)
        }
        .ignoresSafeArea()
        .modifier(BareTitleBar())
        .background(WindowReader { window in
            func bare() {
                window.styleMask.insert(.fullSizeContentView)
                window.titlebarAppearsTransparent = true
                window.titleVisibility = .hidden
                window.titlebarSeparatorStyle = .none
                window.title = uiText("설정")
            }
            DispatchQueue.main.async(execute: bare)
            for name in [NSWindow.didBecomeKeyNotification, NSWindow.didResignKeyNotification] {
                NotificationCenter.default.addObserver(forName: name, object: window, queue: .main) { _ in
                    MainActor.assumeIsolated { bare() }
                }
            }
        })
    }

    @ViewBuilder private var page: some View {
        switch tab {
        case .ai: AIConnectionsPage()
        case .roles: RolesPage { tabName = SettingsTab.ai.rawValue }
        case .cost: CostPage()
        case .sync: SyncPage()
        case .display: DisplayPage()
        case .advanced: AdvancedPage(updater: model.updater)
        }
    }

    private var rail: some View {
        VStack(alignment: .leading, spacing: 2) {
            Color.clear.frame(height: 38)
            ForEach(SettingsTab.allCases) { entry in
                RailEntry(tab: entry, selected: entry == tab, badge: entry == .ai ? connections : nil,
                          alert: entry == .ai && needsSignIn) {
                    tabName = entry.rawValue
                }
            }
            Spacer(minLength: 12)
            VStack(alignment: .leading, spacing: 2) {
                Text(verbatim: "Penbrim for Mac")
                Text(Self.version)
            }
            .font(.system(size: 11.5)).foregroundStyle(Pal.quiet)
            .padding(.horizontal, 8).padding(.bottom, 12)
        }
        .padding(.horizontal, 10)
        .frame(width: 224)
        .frame(maxHeight: .infinity, alignment: .top)
        .background(Pal.sideRail)
    }

    private var connections: Int { ai.builtIns.filter { ai.ready($0) }.count + ai.otherAPIs.count }
    private var needsSignIn: Bool { ai.builtIns.contains { ai.ready($0) && ai.needsSignInAgain($0) } }

    static var version: String {
        let info = Bundle.main.infoDictionary
        let version = info?["CFBundleShortVersionString"] as? String ?? "?"
        let build = info?["CFBundleVersion"] as? String ?? "?"
        return uiText("settings.build", "\(version)", "\(build)")
    }
}

private struct BareTitleBar: ViewModifier {
    func body(content: Content) -> some View {
        if #available(macOS 15.0, *) {
            content.toolbar(removing: .title).toolbarBackgroundVisibility(.hidden, for: .windowToolbar)
        } else {
            content
        }
    }
}

private struct RailEntry: View {
    let tab: SettingsTab
    let selected: Bool
    let badge: Int?
    let alert: Bool
    let choose: () -> Void
    @State private var hovering = false

    var body: some View {
        Button(action: choose) {
            HStack(spacing: 9) {
                Icon(name: tab.icon, size: 17, tint: selected ? Pal.accent : Pal.muted)
                Text(tab.label).font(.system(size: 13.5, weight: selected ? .semibold : .regular))
                    .foregroundStyle(selected ? Pal.accent : Pal.ink)
                Spacer(minLength: 4)
                if alert { Circle().fill(Pal.danger).frame(width: 7, height: 7) }
                else if let badge, badge > 0 {
                    Text("\(badge)").font(.system(size: 11.5, weight: .medium)).foregroundStyle(selected ? Pal.accent : Pal.quiet)
                }
            }
            .padding(.horizontal, 10)
            .frame(height: 36)
            .background(RoundedRectangle(cornerRadius: 9).fill(selected ? Pal.active : hovering ? Pal.hover : .clear))
            .contentShape(Rectangle())
        }
        .buttonStyle(PressStyle(radius: 9))
        .onHover { hovering = $0 }
        .accessibilityLabel(tab.label + (alert ? uiText(", 연결 확인 필요") : badge.map { $0 > 0 ? uiText(", 연결 %@개", "\($0)") : "" } ?? "")
                            + (selected ? uiText(", 선택됨") : ""))
    }
}

private struct RolesPage: View {
    let manage: () -> Void
    @Environment(AppModel.self) private var model
    @Environment(AIModel.self) private var ai

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            SetHead(title: uiText("기능별 모델 지정"), sub: uiText("이 Mac에서 하는 일마다 쓰는 모델이에요. 질문에 쓸 모델은 연결마다 고르고, AI 창 위에서 바꿔요.")) {
                SetButton(label: uiText("AI 연결 관리"), action: manage)
            }
            SetGroup {
                SetRow(title: uiText("AI 창 질문"), desc: chatLine, topAlign: true) {
                    SetButton(label: uiText("AI 연결에서 고르기"), action: manage)
                }
            }
        }
        SuggestSettings()
        NameSettings()
        TutorSettings()
        VStack(alignment: .leading, spacing: 14) {
            SetHead(title: uiText("녹음 전사"))
            SetGroup {
                if case .connected = model.link {
                    SetSwitchRow(title: uiText("태블릿이 맡긴 전사를 이 Mac에서 하기"),
                                 desc: uiText("태블릿 녹음 목록에서 맥에서 전사를 누르면, 이 Mac의 Penbrim이 켜져 있을 때 받아서 글로 바꿔 그 노트에 넣어요."),
                                 isOn: Binding(get: { model.acceptTranscriptions }, set: { model.acceptTranscriptions = $0 }))
                    if let desk = model.desk { DeskState(desk: desk).padding(.horizontal, 16).padding(.bottom, 10) }
                } else {
                    SetRow(title: uiText("태블릿이 맡긴 전사"), desc: uiText("Google Drive를 연결하면 태블릿이 맡긴 녹음을 이 Mac이 받아서 글로 바꿔요."),
                           tag: (uiText("Drive 연결 필요"), .neutral))
                }
            }
            SetFootnote(text: uiText("이 Mac의 전사는 macOS 음성 인식으로 해요. 소리가 이 Mac 밖으로 나가지 않고 요금도 없어요."))
        }
    }

    private var chatLine: String {
        var parts: [String] = []
        for p in ai.builtIns where ai.ready(p) {
            let name = ai.model(p).isEmpty ? uiText("모델 고르기 전") : ai.modelLabel(p)
            let effort = ai.effort(p)
            parts.append("\(ai.label(p)): \(name)" + (effort == "auto" ? "" : " (\(AIModel.effortName(effort)))"))
        }
        if !ai.model(ai.compatible).isEmpty { parts.append(ai.modelLabel(ai.compatible)) }
        return parts.isEmpty ? uiText("연결한 AI가 없어요. AI 연결에서 추가하면 여기 보여요.") : parts.joined(separator: "\n")
    }
}

private struct SuggestSettings: View {
    @Environment(AIModel.self) private var ai
    @State private var catalogs: [String: [AIModelRow]] = [:]

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            SetHead(title: uiText("질문 추천"),
                    sub: uiText("AI 창에 지금 화면에 맞는 질문을 띄워요. 누르면 바로 묻고, 꾹 누르면 입력칸에 넣어 고칠 수 있어요."))
            SetGroup {
                SetSwitchRow(title: uiText("질문 추천 켜기"),
                             desc: ai.suggestOn
                                ? uiText("AI 창을 열어 둔 동안 쪽을 넘기거나, 글을 인용하거나, 답을 받으면 화면 그림과 노트 글을 이 모델에 보내 질문을 새로 골라요.")
                                : uiText("꺼져 있어요. 켜면 보고 있는 화면에 맞는 질문 몇 개를 AI 창에 띄워요."),
                             isOn: Binding(get: { ai.suggestOn }, set: { ai.suggestOn = $0 }))
                if ai.suggestOn {
                    SetHairline()
                    SetRow(title: uiText("추천 모델"), desc: uiText("추천만 하는 일이라 Luna 같은 싼 모델로 충분해요.")) { modelPicker }
                    SetHairline()
                    SetRow(title: uiText("추론"),
                           desc: ai.suggestChoice == nil ? uiText("대화 모델의 추론 단계를 따라요. 모델을 따로 고르면 바꿀 수 있어요.")
                                                         : uiText("낮을수록 빠르고 싸요.")) { effortPicker }
                }
            }
        }
        .task(id: ai.suggestOn) {
            guard ai.suggestOn else { return }
            for p in ai.providers where ai.ready(p) && catalogs[p] == nil {
                catalogs[p] = await ai.catalog(p, refresh: false).models
            }
        }
    }

    private var modelPicker: some View {
        let choice = ai.suggestChoice
        let current = choice.map { $0.provider + "|" + $0.model } ?? ""
        let listed = ai.providers.filter { ai.ready($0) && !(catalogs[$0] ?? []).isEmpty }
        return Picker(uiText("추천 모델"), selection: Binding(get: { current }, set: { picked in
            guard picked != current else { return }
            let parts = picked.split(separator: "|", maxSplits: 1).map(String.init)
            ai.suggestChoice = parts.count == 2 ? ChatSuggestChoice(provider: parts[0], model: parts[1]) : nil
        })) {
            Text(uiText("대화와 같게")).tag("")
            if let choice, !listed.contains(where: { p in p == choice.provider && (catalogs[p] ?? []).contains { $0.id == choice.model } }) {
                Text(ai.suggestLabel(choice)).tag(current)
            }
            ForEach(listed, id: \.self) { p in
                Section(ai.shortName(p)) {
                    ForEach(catalogs[p] ?? []) { entry in
                        Text(entry.label + (entry.imageInput == false ? uiText("  (이미지 안 받음)") : "")).tag(p + "|" + entry.id)
                    }
                }
            }
        }
        .labelsHidden().pickerStyle(.menu).fixedSize()
    }

    @ViewBuilder private var effortPicker: some View {
        if let choice = ai.suggestChoice {
            let levels = ai.suggestEfforts(choice)
            if levels.contains(where: { $0 != "auto" }) {
                let info = ai.metadata(choice.provider, model: choice.model)
                let selected = choice.effort.flatMap { levels.contains($0) ? $0 : nil } ?? "auto"
                Picker(uiText("추론"), selection: Binding(get: { selected }, set: { level in
                    ai.suggestChoice = ChatSuggestChoice(provider: choice.provider, model: choice.model, effort: level == "auto" ? nil : level)
                })) {
                    ForEach(levels, id: \.self) { Text(AIModel.effortName($0, model: info)).tag($0) }
                }
                .labelsHidden().pickerStyle(.menu).fixedSize()
                .help(AIModel.effortHelp(selected, model: info))
            } else {
                Text(uiText("자동 (조절 안 됨)")).font(.system(size: 13)).foregroundStyle(Pal.quiet)
            }
        } else {
            Text(uiText("대화와 같게")).font(.system(size: 13)).foregroundStyle(Pal.quiet)
        }
    }
}

private struct NameSettings: View {
    @Environment(AIModel.self) private var ai
    @State private var catalogs: [String: [AIModelRow]] = [:]

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            SetHead(title: uiText("이름 추천"),
                    sub: uiText("새 대화가 첫 답을 받으면 AI가 대화 이름을 지어요. 이름을 직접 바꾼 대화는 그대로 둬요."))
            SetGroup {
                SetSwitchRow(title: uiText("이름 추천 켜기"),
                             desc: ai.nameOn
                                ? uiText("첫 답을 받은 뒤 첫 질문과 답 앞부분을 이 모델에 보내 짧은 이름을 받아요.")
                                : uiText("꺼져 있어요. 대화 목록에는 첫 질문이 이름 대신 보여요."),
                             isOn: Binding(get: { ai.nameOn }, set: { ai.nameOn = $0 }))
                if ai.nameOn {
                    SetHairline()
                    SetRow(title: uiText("이름 모델"), desc: uiText("짧은 이름만 짓는 일이라 싼 모델로 충분해요.")) { modelPicker }
                    SetHairline()
                    SetRow(title: uiText("추론"),
                           desc: ai.nameChoice == nil ? uiText("대화 모델의 가장 낮은 추론 단계로 지어요. 모델을 따로 고르면 바꿀 수 있어요.")
                                                      : uiText("낮을수록 빠르고 싸요.")) { effortPicker }
                }
            }
        }
        .task(id: ai.nameOn) {
            guard ai.nameOn else { return }
            for p in ai.providers where ai.ready(p) && catalogs[p] == nil {
                catalogs[p] = await ai.catalog(p, refresh: false).models
            }
        }
    }

    private var modelPicker: some View {
        let choice = ai.nameChoice
        let current = choice.map { $0.provider + "|" + $0.model } ?? ""
        let listed = ai.providers.filter { ai.ready($0) && !(catalogs[$0] ?? []).isEmpty }
        return Picker(uiText("이름 모델"), selection: Binding(get: { current }, set: { picked in
            guard picked != current else { return }
            let parts = picked.split(separator: "|", maxSplits: 1).map(String.init)
            ai.nameChoice = parts.count == 2 ? ChatSuggestChoice(provider: parts[0], model: parts[1]) : nil
        })) {
            Text(uiText("대화와 같게")).tag("")
            if let choice, !listed.contains(where: { p in p == choice.provider && (catalogs[p] ?? []).contains { $0.id == choice.model } }) {
                Text(ai.nameLabel(choice)).tag(current)
            }
            ForEach(listed, id: \.self) { p in
                Section(ai.shortName(p)) {
                    ForEach(catalogs[p] ?? []) { entry in Text(entry.label).tag(p + "|" + entry.id) }
                }
            }
        }
        .labelsHidden().pickerStyle(.menu).fixedSize()
    }

    @ViewBuilder private var effortPicker: some View {
        if let choice = ai.nameChoice {
            let levels = ai.nameEfforts(choice)
            if levels.contains(where: { $0 != "auto" }) {
                let info = ai.metadata(choice.provider, model: choice.model)
                let selected = choice.effort.flatMap { levels.contains($0) ? $0 : nil } ?? "auto"
                Picker(uiText("추론"), selection: Binding(get: { selected }, set: { level in
                    ai.nameChoice = ChatSuggestChoice(provider: choice.provider, model: choice.model, effort: level == "auto" ? nil : level)
                })) {
                    ForEach(levels, id: \.self) { Text(AIModel.effortName($0, model: info)).tag($0) }
                }
                .labelsHidden().pickerStyle(.menu).fixedSize()
                .help(AIModel.effortHelp(selected, model: info))
            } else {
                Text(uiText("자동 (조절 안 됨)")).font(.system(size: 13)).foregroundStyle(Pal.quiet)
            }
        } else {
            Text(uiText("가장 낮게")).font(.system(size: 13)).foregroundStyle(Pal.quiet)
        }
    }
}

private struct CostPage: View {
    @State private var tick = 0
    @State private var confirmClear = false

    var body: some View {
        let _ = tick
        let usage = APIUsage.shared
        let now = Date()
        let last = Calendar(identifier: .gregorian).date(byAdding: .month, value: -1, to: now) ?? now
        let thisMonth = usage.month(APIUsage.key(for: now))
        VStack(alignment: .leading, spacing: 14) {
            SetHead(title: uiText("API 비용 추산"), sub: uiText("이 Mac에서 내 API 키로 보낸 토큰으로 계산한 월별 추산이에요.")) {
                SetButton(label: uiText("이번 달 기록 비우기")) { confirmClear = true }
            }
            SetGroup {
                monthRow(title: uiText("이번 달"), date: now, month: thisMonth, strong: true)
                SetHairline()
                monthRow(title: uiText("지난달"), date: last, month: usage.month(APIUsage.key(for: last)), strong: false)
            }
        }
        .alert(uiText("이번 달 기록 비우기"), isPresented: $confirmClear) {
            Button(uiText("취소"), role: .cancel) {}
            Button(uiText("비우기"), role: .destructive) { usage.clear(APIUsage.key(for: now)); tick += 1 }
        } message: {
            Text(uiText("이 Mac에서 센 이번 달 토큰을 지워요. 각 회사의 실제 청구에는 영향이 없어요."))
        }
        .onReceive(NotificationCenter.default.publisher(for: APIUsage.changed).receive(on: RunLoop.main)) { _ in tick += 1 }
        let lines = breakdown(thisMonth)
        if !lines.isEmpty {
            VStack(alignment: .leading, spacing: 14) {
                SetHead(title: uiText("이번 달 모델별 내역"))
                SetGroup {
                    let total = lines.reduce(0) { $0 + ($1.cost ?? 0) }
                    ForEach(Array(lines.enumerated()), id: \.offset) { i, line in
                        if i > 0 { SetHairline() }
                        SetRow(title: line.name, desc: line.detail) {
                            HStack(spacing: 12) {
                                if let cost = line.cost, total > 0 {
                                    ZStack(alignment: .leading) {
                                        Capsule().fill(Pal.neutral)
                                        Capsule().fill(Pal.accent).frame(width: max(3, 110 * cost / total))
                                    }
                                    .frame(width: 110, height: 6)
                                    .accessibilityHidden(true)
                                }
                                Text(line.cost.map { uiText(APIPrices.dollars($0)) } ?? uiText("단가 모름"))
                                    .font(.system(size: 13.5, weight: line.cost == nil ? .regular : .semibold).monospacedDigit())
                                    .foregroundStyle(line.cost == nil ? Pal.quiet : Pal.ink)
                                    .frame(width: 84, alignment: .trailing)
                            }
                        }
                    }
                }
            }
        }
        SetFootnote(text: uiText("이 Mac에서 내 API 키로 보낸 양에 공개 단가(%@ 기준)를 곱한 추산이에요. ChatGPT 계정 로그인으로 물은 것은 플랜 요금이라 빠지고, 단가를 모르는 모델은 합계에서 빼고 따로 적어요. 태블릿에서 쓴 것은 태블릿 설정에 따로 나와요. 실제 청구는 각 회사 사용량 페이지가 기준이에요.", "\(APIPrices.checked)"))
    }

    private func monthRow(title: String, date: Date, month: APIUsage.Month, strong: Bool) -> some View {
        let (dollars, unpriced) = month.cost()
        let empty = month.tokens.isEmpty
        let saved = month.tokens.reduce(0.0) { sum, row in
            guard let price = APIPrices.tokens(for: row.key) else { return sum }
            return sum + Double(row.value[1]) * max(0, price.input - price.cachedInput) / 1_000_000
        }
        let desc = (empty ? uiText("쓴 것 없음") : uiText("AI 답 %@토큰", "\(Self.count(month.tokenCount))"))
            + (saved >= 0.01 ? uiText(" (프롬프트 캐시 절감 약 %@)", "\(APIPrices.dollars(saved))") : "")
            + (unpriced.isEmpty ? "" : "\n" + uiText("단가를 몰라 뺀 모델: %@", unpriced.joined(separator: ", ")))
        return SetRow(title: "\(title) (\(date.formatted(.dateTime.year().month(.wide).locale(InterfaceLanguage.shared.locale))))", desc: desc) {
            Text(empty ? "$0" : uiText("약 %@", uiText(APIPrices.dollars(dollars))))
                .font(.system(size: 16, weight: .semibold).monospacedDigit())
                .foregroundStyle(strong ? Pal.ink : Pal.muted)
        }
    }

    private struct Line { let name: String; let detail: String; let cost: Double? }

    private func breakdown(_ month: APIUsage.Month) -> [Line] {
        month.tokens.map { model, t in
            let cached = t[0] > 0 && t[1] > 0 ? uiText(" (캐시 적중 %@%%)", "\(t[1] * 100 / t[0])") : ""
            return Line(name: model, detail: uiText("%1$@토큰%2$@", "\(Self.count(t[0] + t[2]))", "\(cached)"),
                        cost: APIPrices.chat(model, input: t[0], cached: t[1], output: t[2]))
        }
        .sorted { ($0.cost ?? -1) > ($1.cost ?? -1) }
    }

    static func count(_ n: Int64) -> String {
        let f = NumberFormatter()
        f.numberStyle = .decimal
        f.locale = Locale(identifier: "ko_KR")
        return f.string(from: NSNumber(value: n)) ?? "\(n)"
    }
}

private struct SyncPage: View {
    @Environment(AppModel.self) private var model
    @State private var step: (done: Int, total: Int)?
    @State private var bringing = false
    @State private var result: String?

    private var connected: Bool { if case .connected = model.link { true } else { false } }

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            SetHead(title: uiText("백업 및 동기화"), sub: uiText("Google Drive의 Penbrim 전용 숨김 공간만 써요. 다른 Drive 파일은 보지 못해요.")) {
                SetButton(label: model.syncing ? uiText("동기화하는 중") : uiText("지금 동기화"), icon: "ic_refresh_cw", style: .primary) {
                    Task { await model.refresh() }
                }
                .disabled(!connected || model.syncing).opacity(!connected || model.syncing ? 0.4 : 1)
            }
            SetGroup {
                SetRow(title: "Google Drive", desc: account, tag: linkTag, extra: {
                    if let line = syncLine {
                        Text(line).font(.system(size: 12)).foregroundStyle(Pal.quiet).padding(.top, 2)
                    }
                }) {
                    switch model.link {
                    case .connected:
                        SetButton(label: uiText("이 Mac의 연결 끊기")) { model.signOut() }
                    case .connecting:
                        HStack(spacing: 8) {
                            ProgressView().controlSize(.small)
                            SetButton(label: uiText("취소")) { model.cancelSignIn() }
                        }
                    case .signedOut, .needsClient:
                        SetButton(label: uiText("Google 계정 연결"), style: .primary) { Task { await model.signIn() } }
                            .disabled(model.client == nil).opacity(model.client == nil ? 0.4 : 1)
                    }
                }
                if connected, let seal = sealWords {
                    SetHairline()
                    SetRow(title: uiText("종단간 암호화"), desc: seal.desc, tag: seal.tag) {
                        switch model.backup {
                        case .locked:
                            SetButton(label: uiText("암호 넣기"), style: .primary) {
                                NotificationCenter.default.post(name: .penLensAskPassphrase, object: nil)
                            }
                        case .encryptionRemoved:
                            SetButton(label: uiText("암호화 없이 계속")) { Task { await model.continueWithoutEncryption() } }
                        default:
                            EmptyView()
                        }
                    }
                }
                if !model.clientIsBuiltIn {
                    SetHairline()
                    SetRow(title: uiText("OAuth 클라이언트"), desc: model.client.map { uiText("준비됨 (%@)", "\($0.id.prefix(24))") } ?? uiText("태블릿 앱을 등록한 Google Cloud 프로젝트의 데스크톱 앱 클라이언트 JSON 파일이 필요해요.")) {
                        SetButton(label: model.client == nil ? uiText("파일 고르기") : uiText("다른 파일 고르기")) {
                            let panel = NSOpenPanel()
                            panel.allowedContentTypes = [.json]
                            if panel.runModal() == .OK, let url = panel.url { model.useClientFile(url) }
                        }
                    }
                }
            }
        }
        VStack(alignment: .leading, spacing: 14) {
            SetHead(title: uiText("settings.sync"))
            SetGroup {
                @Bindable var bound = model
                SetSwitchRow(title: uiText("settings.automatic_sync"), desc: waitLine, isOn: $bound.syncSettings.automatic)
                if model.syncSettings.automatic {
                    SetHairline()
                    SetSwitchRow(title: uiText("settings.after_i_stop_writing"), isOn: $bound.syncSettings.afterIdle)
                    if model.syncSettings.afterIdle {
                        SetHairline()
                        SetRow(title: uiText("settings.after_seconds_of_inactivity", Int64(model.syncSettings.idleSeconds))) {
                            Stepper(uiText("settings.after_seconds_of_inactivity", Int64(model.syncSettings.idleSeconds)),
                                    value: $bound.syncSettings.idleSeconds, in: 5...300, step: 5)
                                .labelsHidden()
                        }
                        .background(Pal.bg)
                    }
                    SetHairline()
                    SetSwitchRow(title: uiText("settings.when_i_leave_the_app"), isOn: $bound.syncSettings.onLeave)
                    SetHairline()
                    SetSwitchRow(title: uiText("settings.when_i_quit_the_app"), isOn: $bound.syncSettings.onQuit)
                    SetHairline()
                    SetSwitchRow(title: uiText("settings.when_the_screen_turns_off"), isOn: $bound.syncSettings.onScreenOff)
                }
                SetHairline()
                SetSwitchRow(title: uiText("settings.sync_on_mobile_or_metered_connections"), isOn: $bound.syncSettings.allowMetered)
            }
        }
        if connected {
            SetGroup {
                SetSwitchRow(title: uiText("Drive에만 두기 (저장 공간 아끼기)"), desc: driveOnlyWords,
                             isOn: Binding(get: { model.driveOnly }, set: { model.setDriveOnly($0) }))
                if model.driveOnly {
                    SetHairline()
                    SetRow(title: uiText("내려 둘 기준 기간")) {
                        SetSegments(labels: BackupReader.periods.map { uiText("%@개월", "\($0)") },
                                    selected: BackupReader.periods.firstIndex(of: model.driveOnlyMonths) ?? 0,
                                    spoken: { uiText("%@ 동안 안 쓴 노트", "\($0)") }) { model.setDriveOnlyMonths(BackupReader.periods[$0]) }
                    }
                    .background(Pal.bg)
                }
                if model.awayCount > 0 || bringing {
                    SetHairline()
                    SetRow(title: uiText("지금 Drive에만 있는 노트 %@권", "\(model.awayCount)"), desc: bringLine, extra: {
                        if let result { Text(result).font(.system(size: 12)).foregroundStyle(Pal.quiet).padding(.top, 2) }
                    }) {
                        if !model.driveOnly && model.notes.contains(where: { $0.driveOnly && !model.driveMarks.covers($0) }) {
                            HStack(spacing: 8) {
                                if bringing { ProgressView().controlSize(.small) }
                                SetButton(label: uiText("모두 이 Mac으로 받기")) { bringAll() }.disabled(bringing).opacity(bringing ? 0.4 : 1)
                            }
                        }
                    }
                    .background(Pal.bg)
                }
                let markedFolders = model.driveMarks.folders.filter(model.folderTree.contains).count
                let markedNotes = model.notes.filter { model.driveMarks.notes.contains($0.id) }.count
                if markedFolders + markedNotes > 0 {
                    SetHairline()
                    let parts = [markedFolders > 0 ? uiText("drive.marked_folders", Int64(markedFolders)) : nil,
                                 markedNotes > 0 ? uiText("drive.marked_notes", Int64(markedNotes)) : nil].compactMap { $0 }
                    SetRow(title: uiText("drive.marked", parts.joined(separator: ", ")), desc: uiText("drive.marked_desc")) { EmptyView() }
                        .background(Pal.bg)
                }
            }
        }
        SetGroup {
            SetRow(title: uiText("받아 둔 노트"), desc: uiText("%@권. 이 Mac의 Penbrim 보관 폴더에 있어요.", "\(model.notes.count)")) {
                SetButton(label: uiText("Finder에서 보기")) { NSWorkspace.shared.activateFileViewerSelecting([model.library.root]) }
            }
        }
        SetFootnote(text: uiText("연결 끊기는 이 Mac만 끊어요. 태블릿과 Drive의 백업은 그대로이고, 받아 둔 노트도 남아요.")
                    + (model.awayCount > 0 ? uiText(" Drive에만 둔 노트 %@권은 다시 연결해야 열 수 있어요.", "\(model.awayCount)") : "")
                    + uiText(" 두 기기에서 같은 노트를 따로 고치면 다른 쪽 버전을 사본으로 남겨 둬요."))
    }

    private var waitLine: String? {
        guard connected, model.syncSettings.automatic else { return nil }
        return model.syncWaitReason
    }

    private var account: String {
        switch model.link {
        case .connected(let account): account.isEmpty ? "Google Drive" : account
        case .connecting: uiText("브라우저에서 허용을 누르면 자동으로 돌아와요.")
        case .signedOut, .needsClient: uiText("태블릿에서 연결한 것과 같은 Google 계정으로 로그인하면 노트를 주고받아요.")
        }
    }

    private var sealWords: (desc: String, tag: (String, SetTone))? {
        switch model.backup {
        case .empty: nil
        case .sealed: (uiText("태블릿이 기기에서 암호화한 파일만 Drive에 올라가요. 이 Mac은 풀어 낸 열쇠만 안에 잠가 두고 받아요. 켜고 끄기와 암호 바꾸기는 태블릿에서 해요."), (uiText("켜짐"), .ok))
        case .locked: (uiText("이 Drive 백업은 암호화돼 있어요. 태블릿에서 정한 동기화 암호를 넣어야 노트를 받기 시작해요."), (uiText("암호 필요"), .warn))
        case .encryptionRemoved: (uiText("태블릿에서 암호화를 껐거나 암호화한 백업을 지웠어요. 확인하고 계속 받을지 골라 주세요."), (uiText("변경됨"), .warn))
        case .plain: (uiText("태블릿의 설정, 백업 및 동기화에서 켜면 노트를 기기에서 암호화해 올려요."), (uiText("꺼짐"), .neutral))
        }
    }

    private var linkTag: (String, SetTone) {
        switch model.link {
        case .connected: (uiText("연결됨"), .ok)
        case .connecting: (uiText("연결 중"), .neutral)
        case .signedOut, .needsClient: (uiText("연결 안 됨"), .neutral)
        }
    }

    private var syncLine: String? {
        guard connected else { return nil }
        if model.syncing {
            if let p = model.progress, p.total > 0 { return uiText("받는 중 %1$@/%2$@", "\(min(p.done + 1, p.total))", "\(p.total)") }
            return uiText("동기화하는 중")
        }
        guard let last = model.lastSync else { return nil }
        let when = last.formatted(Date.FormatStyle(date: .abbreviated, time: .shortened, locale: InterfaceLanguage.shared.locale))
        return uiText("마지막 동기화 %@", when)
    }

    private var driveOnlyWords: String {
        model.driveOnly
            ? uiText("%@개월 동안 안 쓴 노트는 이 Mac에서 내려 두고 Drive 백업에만 남겨요. 목록에는 그대로 있고, 누르면 받아서 열어요. 즐겨찾기는 내려 두지 않아요.", "\(model.driveOnlyMonths)")
            : uiText("오래 안 쓴 노트를 이 Mac에서 내려 두고 Drive 백업에만 남겨 공간을 비워요.")
    }

    private var bringLine: String? {
        guard bringing else { return model.driveOnly ? uiText("Drive에만 두기를 끄면 모두 받을 수 있어요.") : nil }
        return step.map { uiText("Drive에서 노트를 받는 중 (%1$@/%2$@)", "\(min($0.done + 1, $0.total))", "\($0.total)") } ?? uiText("Drive에서 노트를 받는 중")
    }

    private func bringAll() {
        bringing = true
        result = nil
        step = nil
        Task {
            let said = await model.bringAllBack { done, total in Task { @MainActor in step = (done, total) } }
            bringing = false
            step = nil
            result = said
        }
    }
}

private struct DisplayPage: View {
    @AppStorage(ScreenMode.key) private var mode = ScreenMode.system.rawValue
    @AppStorage(NoteDark.key) private var noteDark = true

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            SetHead(title: uiText("화면"), sub: uiText("앱 배경과 노트 색을 정해요."))
            SetGroup {
                ForEach(Array(ScreenMode.allCases.enumerated()), id: \.element.rawValue) { i, choice in
                    if i > 0 { SetHairline() }
                    SetRadioRow(title: choice.label, desc: words(choice), selected: mode == choice.rawValue,
                                spoken: uiText("화면 모드: %@", "\(choice.label)")) {
                        mode = choice.rawValue
                        choice.apply()
                    }
                }
                SetHairline()
                SetSwitchRow(title: uiText("다크 모드일 때 노트 색 조절"),
                             desc: uiText("어두운 화면에서 손글씨 쪽과 PDF 쪽의 종이, 줄, 필기, 글 색의 밝기를 뒤집어 보여 줘요. 넣은 그림, 내보내기와 AI에 보내는 그림은 원래 색 그대로예요."),
                             isOn: Binding(get: { noteDark }, set: { NoteDark.set($0) }))
            }
        }
        VStack(alignment: .leading, spacing: 14) {
            SetHead(title: uiText("language.title"))
            SetGroup {
                let language = InterfaceLanguage.shared
                ForEach(Array(InterfaceLanguage.Choice.allCases.enumerated()), id: \.element) { i, choice in
                    if i > 0 { SetHairline() }
                    SetRadioRow(title: Self.languageName(choice), selected: language.choice == choice,
                                spoken: uiText("language.title") + ": " + Self.languageName(choice)) {
                        language.choice = choice
                    }
                }
            }
        }
    }

    static func languageName(_ choice: InterfaceLanguage.Choice) -> String {
        switch choice {
        case .system: uiText("language.system")
        case .ko: "한국어"
        case .en: "English"
        }
    }

    private func words(_ mode: ScreenMode) -> String {
        switch mode {
        case .system: uiText("macOS의 다크 모드 설정에 맞춰 바뀌어요.")
        case .light: uiText("밝은 종이 톤을 그대로 써요.")
        case .dark: uiText("앱의 창과 목록이 어두운 색으로 바뀌어요. 쪽과 PDF는 원래 색 그대로예요.")
        }
    }
}

private struct AdvancedPage: View {
    @ObservedObject var updater: AppUpdater
    @Environment(AIModel.self) private var ai
    @State private var consentSaid: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            SetHead(title: uiText("고급 설정"), sub: uiText("대화 보관, AI 캐시, AI 전송 확인, 앱 업데이트를 다뤄요."))
            SetGroup {
                let openAI = ChatProvider.openAI.rawValue
                if ai.keepsConversations(openAI) != nil && ai.ready(openAI) {
                    SetSwitchRow(title: uiText("대화를 OpenAI에 보관하고 이어 묻기"),
                                 desc: uiText("OpenAI API에만 해당해요. 켜면 새 질문만 보내고 대화는 OpenAI에 보관돼요. 끄면(기본) 앞 차례를 이 기기에서 매번 보내요."),
                                 isOn: Binding(get: { ai.keepsConversations(openAI) ?? false }, set: { ai.setKeepsConversations(openAI, $0) }))
                    SetHairline()
                    if ai.keepsConversations(openAI) == true {
                        SetRow(title: uiText("보관 기간"), desc: ai.openAIKeepLength == .days30
                               ? uiText("OpenAI가 30일 뒤 지워요. 그 뒤에 이어 물으면 앞 차례를 이 기기에서 다시 보내요.")
                               : uiText("이 앱에서 대화를 지울 때까지 OpenAI에 남아요. 대화를 지우면 OpenAI에서도 지워요. 그때 인터넷이 없으면 나중에 다시 지워요.")) {
                            Picker(uiText("보관 기간"), selection: Binding(get: { ai.openAIKeepLength }, set: { ai.openAIKeepLength = $0 })) {
                                Text(uiText("30일")).tag(OpenAIKeepLength.days30)
                                Text(uiText("지울 때까지")).tag(OpenAIKeepLength.untilDeleted)
                            }
                            .labelsHidden().pickerStyle(.menu).fixedSize()
                        }
                        SetHairline()
                    }
                }
                SetSwitchRow(title: uiText("AI 캐시"),
                             desc: uiText("켜면 한 대화에서는 첫 질문 때 만든 노트 PDF를 그대로 다시 보내서, AI 회사가 앞부분을 캐시에서 읽고 값이 줄어요. 지금 보는 쪽은 화면 이미지로 따로 가요. 끄면 질문마다 지금 노트로 PDF를 새로 만들고 캐시를 요청하지 않아요."),
                             isOn: Binding(get: { ai.aiCache }, set: { ai.aiCache = $0 }))
                SetHairline()
                SetRow(title: uiText("AI로 보내기 전 확인 다시 보기"), desc: consentSaid ?? uiText("처음 질문할 때 무엇을 보내는지 묻는 창을 다시 보여 줘요.")) {
                    SetButton(label: uiText("다시 묻기")) {
                        for p in ChatProvider.allCases { ChatConsent.setAgreed(false, for: p) }
                        consentSaid = uiText("다음에 AI로 보낼 때 다시 물어요.")
                    }
                }
            }
        }
        SetGroup {
            SetRow(title: uiText("앱 업데이트"), desc: uiText("Penbrim for Mac %@. 앱을 열 때와 노트를 받은 뒤 GitHub 공개 릴리스를 30분에 한 번 확인해요.", "\(SettingsWindow.version)"),
                   topAlign: true, extra: {
                VStack(alignment: .leading, spacing: 6) {
                    Text(updateMessage).font(.system(size: 12)).foregroundStyle(Pal.quiet).fixedSize(horizontal: false, vertical: true)
                    if case .downloading(let fraction) = updater.state { ProgressView(value: fraction).frame(maxWidth: 240) }
                }
                .padding(.top, 4)
            }) {
                HStack(spacing: 8) {
                    SetButton(label: uiText("업데이트 확인")) { Task { await updater.check() } }.disabled(busy).opacity(busy ? 0.4 : 1)
                    if case .ready = updater.state {
                        SetButton(label: uiText("설치하고 다시 열기"), style: .primary) { Task { await updater.installAndRelaunch() } }
                    }
                }
            }
        }
        SetFootnote(text: uiText("업데이트는 설치하고 다시 열기를 눌러야 바뀌어요. 받아 둔 노트와 연결은 그대로예요."))
    }

    private var updateMessage: String {
        switch updater.state {
        case .downloading(let fraction): return uiText("updates.downloading", "\(Int(fraction * 100))")
        case .ready(let version, let build): return uiText("updates.ready", version, "\(build)")
        default: return uiMessage(updater.state.message)
        }
    }

    private var busy: Bool {
        switch updater.state {
        case .checking, .downloading: true
        default: false
        }
    }
}

extension Notification.Name {
    static let penLensAskPassphrase = Notification.Name("kr.penlens.ask-passphrase")
}
