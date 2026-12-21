import AppKit
import PenLensSync
import SwiftUI

enum ConnectionLetters {
    static func of(builtIn p: String) -> String {
        switch ChatProvider(rawValue: p) {
        case .chatGPT: "CG"
        case .openAI: "OA"
        case .claude: "CL"
        default: "API"
        }
    }

    static func of(kind: String) -> String {
        switch kind {
        case "deepseek": "DS"
        case "openrouter": "OR"
        case "gemini": "GM"
        case "wiro": "WR"
        case "groq": "GQ"
        case "together": "TG"
        case "mistral": "MS"
        case "xai": "XA"
        case "moonshot": "KM"
        case "local": "PC"
        default: "API"
        }
    }

    static func about(builtIn p: String) -> String {
        switch ChatProvider(rawValue: p) {
        case .chatGPT: uiText("쓰던 ChatGPT 플랜으로 로그인해 써요.")
        case .openAI: uiText("platform.openai.com의 API 키로 질문하고 화면 이미지를 읽어요.")
        case .claude: uiText("console.anthropic.com에서 만든 API 키를 연결해요.")
        default: ""
        }
    }
}

struct AIConnectionsPage: View {
    @Environment(AIModel.self) private var ai
    @State private var added: [String] = []
    @State private var open: String?
    @State private var adding = false
    @State private var addingKind: String?

    var body: some View {
        let shown = ai.builtIns.filter { ai.ready($0) || added.contains($0) }
        let others = ai.otherAPIs
        Group { if shown.isEmpty && others.isEmpty { empty } else { list(shown, others) } }
            .modifier(AddSheet(adding: $adding, kind: addingKind, added: added, open: $open, addedList: $added))
    }

    private var empty: some View {
        VStack(alignment: .leading, spacing: 16) {
            VStack(spacing: 6) {
                BrimMark(size: 24).padding(.bottom, 6)
                Text(uiText("아직 연결된 서비스가 없어요")).font(.system(size: 14, weight: .medium)).foregroundStyle(Pal.ink)
                Text(uiText("아래에서 하나를 연결하면 브림에게 물어볼 수 있어요.")).font(.system(size: 13)).foregroundStyle(Pal.muted)
                    .multilineTextAlignment(.center).fixedSize(horizontal: false, vertical: true)
            }
            .padding(20)
            .frame(maxWidth: .infinity)
            .background(RoundedRectangle(cornerRadius: 12).fill(Pal.neutral))
            VStack(spacing: 8) {
                StartRow(letters: "API", title: uiText("API 키"),
                         about: uiText("OpenAI, Claude, Gemini 같은 서비스의 API 키로 연결해요.")) { addingKind = nil; adding = true }
                if let chatGPT = ai.builtIns.first(where: { ai.isChatGPT($0) }) {
                    StartRow(letters: ConnectionLetters.of(builtIn: chatGPT), title: uiText("ChatGPT 계정"),
                             about: ConnectionLetters.about(builtIn: chatGPT)) {
                        if !added.contains(chatGPT) { added.append(chatGPT) }
                        open = chatGPT
                    }
                }
                if let local = OtherAPIs.kinds.first(where: { $0.id == "local" }) {
                    StartRow(letters: ConnectionLetters.of(kind: local.id), local: true, title: uiText(local.name), about: uiText(local.about)) {
                        addingKind = local.id; adding = true
                    }
                }
            }
            HStack(alignment: .top, spacing: 12) {
                Icon(name: "ic_lock", size: 20, tint: Pal.ok)
                VStack(alignment: .leading, spacing: 2) {
                    Text(uiText("보내는 것은 내가 정해요")).font(.system(size: 13, weight: .bold)).foregroundStyle(Pal.ink)
                    Text(uiText("브림에게 물을 때 고른 화면과 노트만 연결한 서비스로 가요. 키와 ChatGPT 로그인은 암호화해 같은 Google 계정의 기기끼리 함께 쓰고, 다른 API의 주소와 키는 이 Mac에만 둬요."))
                        .font(.system(size: 12)).foregroundStyle(Pal.muted).fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: 0)
            }
            .padding(14)
            .background(RoundedRectangle(cornerRadius: 12).fill(Pal.okBg))
        }
    }

    private func list(_ shown: [String], _ others: [OtherAPI]) -> some View {
        VStack(alignment: .leading, spacing: 14) {
            SetHead(title: uiText("내가 추가한 AI 연결"),
                    sub: uiText("추가한 것만 여기와 AI 창의 모델 목록에 보여요. 키나 주소를 넣으면 모델 목록을 알아서 불러와요.")) {
                SetButton(label: uiText("연결 추가"), icon: "ic_plus", style: .primary, spoken: uiText("AI 연결 추가")) { addingKind = nil; adding = true }
            }
            SetGroup {
                ForEach(Array(shown.enumerated()), id: \.element) { i, p in
                    if i > 0 { SetHairline() }
                    BuiltInConnection(provider: p, open: $open) { added.removeAll { $0 == p } }
                }
                ForEach(Array(others.enumerated()), id: \.element.id) { i, api in
                    if i > 0 || !shown.isEmpty { SetHairline() }
                    OtherConnection(api: api, open: $open)
                }
            }
            SetFootnote(text: uiText("키와 ChatGPT 로그인은 암호화해 같은 Google 계정의 기기끼리 함께 써요. 다른 API의 주소와 키는 이 Mac에만 둬요. ")
                        + uiText("질문할 때만 보낼 맥락으로 고른 화면과 노트가 그 AI로 가요."))
        }
    }
}

private struct AddSheet: ViewModifier {
    @Binding var adding: Bool
    let kind: String?
    let added: [String]
    @Binding var open: String?
    @Binding var addedList: [String]
    @Environment(AIModel.self) private var ai

    func body(content: Content) -> some View {
        content.sheet(isPresented: $adding) {
            AddConnectionSheet(added: added, start: kind) { result in
                adding = false
                switch result {
                case .chatGPT: if !addedList.contains(ChatProvider.chatGPT.rawValue) { addedList.append(ChatProvider.chatGPT.rawValue) }
                    open = ChatProvider.chatGPT.rawValue
                case .provider(let p): open = p
                case .other(let id): open = "other:" + id
                case .none: break
                }
            }
            .environment(ai)
        }
    }
}

private struct StartRow: View {
    let letters: String
    var local = false
    let title: String
    let about: String
    let connect: () -> Void

    var body: some View {
        HStack(spacing: 12) {
            ProvBadge(letters: letters, local: local, size: 40)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.system(size: 13, weight: .semibold)).foregroundStyle(Pal.ink)
                Text(about).font(.system(size: 12)).foregroundStyle(Pal.muted).lineLimit(2)
            }
            Spacer(minLength: 8)
            ActionButton(label: uiText("연결"), kind: .primary, height: 30, size: 12, action: connect)
                .accessibilityLabel(uiText("%@ 연결", title))
        }
        .padding(.horizontal, 14)
        .frame(minHeight: 64)
        .background(RoundedRectangle(cornerRadius: 12).fill(Pal.paper))
        .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(Pal.border, lineWidth: 1))
    }
}

private struct ConnectionHead: View {
    let letters: String
    var local = false
    let name: String
    let sub: String
    let tag: (String, SetTone)
    let isOpen: Bool
    let toggle: () -> Void

    var body: some View {
        Button(action: toggle) {
            HStack(spacing: 12) {
                ProvBadge(letters: letters, local: local)
                VStack(alignment: .leading, spacing: 2) {
                    Text(name).font(.system(size: 14, weight: .semibold)).foregroundStyle(Pal.ink).lineLimit(1)
                    Text(sub).font(.system(size: 12)).foregroundStyle(Pal.muted).lineLimit(1).truncationMode(.middle)
                }
                Spacer(minLength: 8)
                StatusTag(label: tag.0, tone: tag.1)
                Icon(name: "ic_chevron_down", size: 16, tint: Pal.quiet)
                    .rotationEffect(.degrees(isOpen ? 180 : 0))
                    .animation(Motion.easeOut, value: isOpen)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
            .frame(minHeight: 58)
            .contentShape(Rectangle())
        }
        .buttonStyle(RowStyle(radius: 0))
        .accessibilityLabel("\(name) \(isOpen ? uiText("접기") : uiText("자세히 보기"))")
        .accessibilityValue(tag.0)
    }
}

private struct ConnectionDetail<Content: View>: View {
    @ViewBuilder var content: () -> Content
    var body: some View {
        VStack(alignment: .leading, spacing: 12) { content() }
            .padding(.leading, 60).padding(.trailing, 16).padding(.top, 12).padding(.bottom, 14)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Pal.bg)
    }
}

private struct ModelChoices: View {
    let provider: String
    let catalog: [AIModelRow]
    @Environment(AIModel.self) private var ai

    var body: some View {
        let label = ai.label(provider)
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text(uiText("질문에 쓸 모델")).font(.system(size: 13)).foregroundStyle(Pal.muted)
                Spacer(minLength: 12)
                Picker(uiText("%@ 모델 선택", "\(label)"), selection: Binding(get: { ai.model(provider) }, set: { ai.choose(provider, model: $0) })) {
                    if ai.model(provider).isEmpty || !catalog.contains(where: { $0.id == ai.model(provider) }) {
                        Text(ai.model(provider).isEmpty ? uiText("모델 선택") : ai.modelLabel(provider)).tag(ai.model(provider))
                    }
                    ForEach(catalog) { entry in
                        Text(entry.label + (entry.imageInput == false ? uiText("  (이미지 안 받음)") : "")).tag(entry.id)
                    }
                }
                .labelsHidden().pickerStyle(.menu).fixedSize()
            }
            HStack {
                Text(uiText("추론 강도")).font(.system(size: 13)).foregroundStyle(Pal.muted)
                Spacer(minLength: 12)
                let efforts = ai.efforts(provider)
                let info = ai.metadata(provider)
                if efforts.contains(where: { $0 != "auto" }) {
                    Picker(uiText("%@ 추론 강도", "\(label)"), selection: Binding(get: { ai.effort(provider) }, set: { ai.chooseEffort(provider, $0) })) {
                        ForEach(efforts, id: \.self) { level in
                            Text(AIModel.effortName(level, model: info)).tag(level)
                                .help(AIModel.effortHelp(level, model: info))
                        }
                    }
                    .labelsHidden().pickerStyle(.menu).fixedSize()
                } else {
                    Text(ai.model(provider).isEmpty ? uiText("모델을 고르면 정해요") : uiText("자동 (조절 안 됨)"))
                        .font(.system(size: 13)).foregroundStyle(Pal.quiet)
                }
            }
            let hint = AIModel.effortHelp(ai.effort(provider), model: ai.metadata(provider))
            if !hint.isEmpty { Text(verbatim: hint).font(.system(size: 12)).foregroundStyle(Pal.quiet) }
            if !note.isEmpty { Text(note).font(.system(size: 12)).foregroundStyle(Pal.warn) }
        }
    }

    private var note: String {
        guard !catalog.isEmpty else { return "" }
        let chosen = ai.model(provider)
        if chosen.isEmpty { return uiText("질문에 쓸 모델을 골라 주세요.") }
        if !catalog.contains(where: { $0.id == chosen }) { return uiText("고른 모델이 지금 목록에 없어요. 다시 골라 주세요.") }
        return ""
    }
}

private struct BuiltInConnection: View {
    let provider: String
    @Binding var open: String?
    var removed: () -> Void
    @Environment(AIModel.self) private var ai
    @State private var key = ""
    @State private var status: String?
    @State private var catalog: [AIModelRow] = []
    @State private var catalogMessage = ""
    @State private var loading = false
    @State private var signingIn = false
    @State private var confirmRemove = false

    private var isOpen: Bool { open == provider }
    private var isChat: Bool { ai.isChatGPT(provider) }

    var body: some View {
        let ready = ai.ready(provider)
        VStack(spacing: 0) {
            ConnectionHead(letters: ConnectionLetters.of(builtIn: provider), name: ai.label(provider), sub: sub(ready), tag: tag(ready),
                           isOpen: isOpen) { withAnimation(Motion.settle) { open = isOpen ? nil : provider } }
            if isOpen {
                SetHairline()
                ConnectionDetail {
                    if isChat { account(ready) } else { keyPart(ready) }
                    if ready { ModelChoices(provider: provider, catalog: catalog) }
                    if !isChat {
                        HStack(spacing: 8) {
                            SetButton(label: uiText("모델 목록 새로고침"), icon: "ic_refresh_cw") { Task { await load(refresh: true) } }
                                .disabled(loading || !ready).opacity(loading || !ready ? 0.4 : 1)
                            Spacer(minLength: 8)
                            if ready { SetButton(label: uiText("연결 해제"), style: .danger, spoken: uiText("%@ 연결 해제", "\(ai.label(provider))")) { confirmRemove = true } }
                        }
                    }
                    if let line = statusLine(ready) {
                        Text(line).font(.system(size: 12.5)).foregroundStyle(Pal.muted).fixedSize(horizontal: false, vertical: true)
                    }
                    if ai.keepsConversations(provider) != nil && ready {
                        Text(uiText("대화를 OpenAI에 보관하고 이어 묻기는 고급 설정에 있어요.")).font(.system(size: 12)).foregroundStyle(Pal.quiet)
                    }
                    ModelPreview(models: catalog)
                }
                .transition(.opacity)
            }
        }
        .task(id: ready) { if ready { await load(refresh: false) } else { catalog = [] } }
        .alert(isChat ? uiText("ChatGPT 연결 해제") : uiText("%@ 연결 해제", "\(ai.label(provider))"), isPresented: $confirmRemove) {
            Button(uiText("취소"), role: .cancel) {}
            Button(uiText("연결 해제"), role: .destructive) { remove() }
        } message: {
            Text(isChat ? uiText("같은 Google 계정의 모든 기기에서 연결을 해제해요. 노트나 대화는 지우지 않아요.")
                 : uiText("저장한 키를 지워요. 같은 Google 계정으로 함께 쓰는 기기에서도 빠져요. 노트와 대화는 그대로예요."))
        }
    }

    private func sub(_ ready: Bool) -> String {
        let count = catalog.isEmpty ? "" : uiText(", 모델 %@개", "\(catalog.count)")
        if isChat {
            if signingIn { return uiText("브라우저에서 로그인하는 중") }
            if ready && ai.needsSignInAgain(provider) { return (ai.account(provider).map { "\($0), " } ?? "") + uiText("로그인 만료됨") }
            if ready { return (ai.account(provider) ?? uiText("ChatGPT 계정")) + count }
            return ConnectionLetters.about(builtIn: provider)
        }
        return ready ? uiText("API 키 저장됨") + count : uiText("API 키를 넣어 주세요.")
    }

    private func tag(_ ready: Bool) -> (String, SetTone) {
        if isChat {
            if signingIn { return (uiText("로그인 중"), .neutral) }
            if ready && ai.needsSignInAgain(provider) { return (uiText("만료됨"), .warn) }
            return ready ? (uiText("로그인됨"), .ok) : (uiText("로그인 전"), .neutral)
        }
        return ready ? (uiText("연결됨"), .ok) : (uiText("키 필요"), .warn)
    }

    private func statusLine(_ ready: Bool) -> String? {
        if let status { return status }
        if loading { return uiText("모델 목록을 불러오는 중이에요.") }
        if ready && catalog.isEmpty && !catalogMessage.isEmpty { return catalogMessage }
        if let source = ai.source(provider) { return source }
        return nil
    }

    @ViewBuilder private func keyPart(_ ready: Bool) -> some View {
        KVRow(key: uiText("API 키"), value: ready ? uiText("암호화해 저장됨") : uiText("저장 안 됨"))
        HStack(spacing: 8) {
            SecureField(ready ? uiText("새 키로 바꿀 때만 넣어 주세요") : uiText("%@ 키", "\(ai.label(provider))"), text: $key)
                .setField()
                .accessibilityLabel(uiText("%@ 키", "\(ai.label(provider))"))
                .onSubmit(saveKey)
            SetButton(label: ready ? uiText("키 바꾸기") : uiText("키 저장")) { saveKey() }
                .disabled(key.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                .opacity(key.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? 0.4 : 1)
        }
    }

    private func saveKey() {
        let typed = key.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !typed.isEmpty else { return }
        do {
            try ai.setKey(typed, for: provider)
            key = ""
            status = nil
            Task { await load(refresh: true) }
        } catch {
            status = AIModel.message(error, fallback: uiText("입력을 확인해 주세요."))
        }
    }

    @ViewBuilder private func account(_ ready: Bool) -> some View {
        if signingIn {
            SetBanner(title: uiText("브라우저에서 ChatGPT 로그인"), desc: uiText("브라우저에서 로그인을 마치면 여기로 돌아와요.")) {
                HStack(spacing: 8) {
                    ProgressView().controlSize(.small)
                    SetButton(label: uiText("로그인 취소")) { ai.cancelSignIn() }
                }
            }
        } else if ready && ai.needsSignInAgain(provider) {
            SetBanner(tone: .warn, title: uiText("로그인이 만료됐어요"), desc: uiText("다시 로그인하면 이전 대화와 모델 설정을 그대로 이어서 써요.")) {
                HStack(spacing: 8) {
                    SetButton(label: uiText("다시 로그인"), style: .primary) { signIn() }
                    SetButton(label: uiText("다른 계정으로 바꾸기")) { signIn(switching: true) }
                    Spacer(minLength: 8)
                    SetButton(label: uiText("연결 해제"), style: .danger, spoken: uiText("ChatGPT 연결 해제")) { confirmRemove = true }
                }
            }
        } else if ready {
            SetBanner {
                KVRow(key: uiText("연결된 계정"), value: ai.account(provider) ?? uiText("확인 중"))
                KVRow(key: uiText("플랜"), value: uiText("개인 플랜 범위 안에서 사용"))
                HStack(spacing: 8) {
                    SetButton(label: uiText("계정 바꾸기")) { signIn(switching: true) }
                    SetButton(label: uiText("모델 목록 새로고침"), icon: "ic_refresh_cw") { Task { await load(refresh: true) } }
                        .disabled(loading).opacity(loading ? 0.4 : 1)
                    Spacer(minLength: 8)
                    SetButton(label: uiText("연결 해제"), style: .danger, spoken: uiText("ChatGPT 연결 해제")) { confirmRemove = true }
                }
                .padding(.top, 2)
            }
        } else {
            SetBanner(title: uiText("브라우저에서 ChatGPT 로그인"), desc: uiText("개인 플랜의 지원 범위 안에서 써요. 로그인하면 쓸 수 있는 모델 목록을 불러와요.")) {
                SetButton(label: uiText("ChatGPT 로그인"), style: .primary) { signIn() }
            }
        }
    }

    private func signIn(switching: Bool = false) {
        signingIn = true
        status = nil
        let before = ai.account(provider)
        Task {
            do {
                try await ai.signIn(provider, switching: switching)
                let now = ai.account(provider)
                status = switching && now != before ? uiText("ChatGPT 계정을 %@(으)로 바꿨어요.", "\(now ?? uiText("새 계정"))")
                    : before != nil ? uiText("ChatGPT에 다시 로그인했어요.") : nil
            } catch is CancellationError {} catch { status = AIModel.message(error) }
            signingIn = false
        }
    }

    private func load(refresh: Bool) async {
        loading = true
        let result = await ai.catalog(provider, refresh: refresh)
        catalog = result.models.sorted { a, b in
            let ai = a.imageInput == false, bi = b.imageInput == false
            return ai != bi ? !ai : a.label.lowercased() < b.label.lowercased()
        }
        catalogMessage = result.message
        loading = false
    }

    private func remove() {
        Task {
            do {
                if isChat { try await ai.signOut(provider) } else { try ai.removeKey(for: provider) }
                status = nil
                open = nil
                removed()
            } catch { status = AIModel.message(error) }
        }
    }
}

private struct OtherConnection: View {
    let api: OtherAPI
    @Binding var open: String?
    @Environment(AIModel.self) private var ai
    @State private var name = ""
    @State private var url = ""
    @State private var key = ""
    @State private var editing = false
    @State private var status: String?
    @State private var catalog: [AIModelRow] = []
    @State private var loading = false
    @State private var confirmRemove = false

    private var rowKey: String { "other:" + api.id }
    private var isOpen: Bool { open == rowKey }
    private var kind: OtherAPIs.Kind { OtherAPIs.kinds.first { $0.id == api.kind } ?? OtherAPIs.kinds[OtherAPIs.kinds.count - 1] }
    private var local: Bool { OtherAPIs.isLocal(api.baseURL) }
    private var mine: Bool { OtherAPIs.split(ai.model(ai.compatible))?.id == api.id }

    var body: some View {
        VStack(spacing: 0) {
            ConnectionHead(letters: ConnectionLetters.of(kind: api.kind), local: local, name: api.name,
                           sub: api.baseURL + (catalog.isEmpty ? "" : uiText(", 모델 %@개", "\(catalog.count)")),
                           tag: local ? (uiText("내 네트워크"), .ok) : (uiText("연결됨"), .ok), isOpen: isOpen) {
                withAnimation(Motion.settle) { open = isOpen ? nil : rowKey }
            }
            if isOpen {
                SetHairline()
                ConnectionDetail {
                    KVRow(key: uiText("연결 주소"), value: api.baseURL, mono: true)
                    KVRow(key: kind.needsKey ? uiText("API 키") : uiText("인증"), value: ai.otherHasKey(api.id) ? uiText("이 Mac에 저장됨") : uiText("없음"))
                    HStack {
                        Text(uiText("질문에 쓸 모델")).font(.system(size: 13)).foregroundStyle(Pal.muted)
                        Spacer(minLength: 12)
                        Picker(uiText("%@ 모델 선택", "\(api.name)"), selection: Binding(get: { mine ? ai.model(ai.compatible) : "" },
                                                                    set: { if !$0.isEmpty { ai.choose(ai.compatible, model: $0) } })) {
                            if !mine { Text(uiText("이 연결의 모델 고르기")).tag("") }
                            else if !catalog.contains(where: { $0.id == ai.model(ai.compatible) }) {
                                Text(ai.modelLabel(ai.compatible)).tag(ai.model(ai.compatible))
                            }
                            ForEach(catalog) { entry in
                                Text(short(entry.label) + (entry.imageInput == false ? uiText("  (글만)") : "")).tag(entry.id)
                            }
                        }
                        .labelsHidden().pickerStyle(.menu).fixedSize()
                    }
                    HStack(spacing: 8) {
                        SetButton(label: uiText("모델 목록 새로고침"), icon: "ic_refresh_cw") { Task { await load() } }
                            .disabled(loading).opacity(loading ? 0.4 : 1)
                        SetButton(label: editing ? uiText("고치기 닫기") : uiText("고치기")) { editing.toggle() }
                        Spacer(minLength: 8)
                        SetButton(label: uiText("연결 지우기"), style: .danger, spoken: uiText("%@ 연결 지우기", "\(api.name)")) { confirmRemove = true }
                    }
                    if editing {
                        VStack(alignment: .leading, spacing: 6) {
                            SetLabel(text: uiText("표시 이름"))
                            TextField(uiText("연결 이름"), text: $name).setField()
                            SetLabel(text: uiText("API 주소 (Base URL)")).padding(.top, 4)
                            TextField("https://.../v1", text: $url).setField(mono: true)
                            SetLabel(text: kind.needsKey ? uiText("API 키") : uiText("인증 토큰 (필요할 때만)")).padding(.top, 4)
                            SecureField(ai.otherHasKey(api.id) ? uiText("저장됨 (바꿀 때만 입력)") : uiText("없으면 비워 두세요"), text: $key).setField()
                            HStack { Spacer(); SetButton(label: uiText("저장"), style: .primary) { save() } }.padding(.top, 4)
                        }
                    }
                    if let status { Text(status).font(.system(size: 12.5)).foregroundStyle(Pal.muted).fixedSize(horizontal: false, vertical: true) }
                    ModelPreview(models: catalog)
                }
                .transition(.opacity)
            }
        }
        .onAppear { name = api.name; url = api.baseURL }
        .task(id: api.id) { await load() }
        .alert(uiText("%@ 연결 지우기", "\(api.name)"), isPresented: $confirmRemove) {
            Button(uiText("취소"), role: .cancel) {}
            Button(uiText("지우기"), role: .destructive) {
                do { try ai.removeOther(api.id); open = nil } catch { status = AIModel.message(error) }
            }
        } message: {
            Text(uiText("이 Mac에 저장한 주소와 키를 지워요. 노트와 대화는 그대로예요."))
        }
    }

    private func short(_ label: String) -> String { String(label.split(separator: "  (").first ?? Substring(label)) }

    private func load() async {
        loading = true
        status = uiText("모델 목록을 불러오는 중이에요.")
        let result = await ai.otherCatalog(api)
        catalog = result.models
        status = result.message
        loading = false
    }

    private func save() {
        var next = api
        next.name = name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? uiText(kind.name) : name
        next.baseURL = url
        do {
            try ai.saveOther(next, key: key.trimmingCharacters(in: .whitespacesAndNewlines))
            key = ""
            editing = false
            Task { await load() }
        } catch {
            status = AIModel.message(error, fallback: uiText("입력을 확인해 주세요."))
        }
    }
}

enum AddedConnection { case chatGPT, provider(String), other(String), none }

struct AddConnectionSheet: View {
    let added: [String]
    var start: String? = nil
    let done: (AddedConnection) -> Void
    @Environment(AIModel.self) private var ai

    private enum Step: Equatable { case list, key(String), other(String) }
    @State private var step = Step.list
    @State private var name = ""
    @State private var url = ""
    @State private var key = ""
    @State private var note = ""
    @State private var noteTone: SetTone = .neutral
    @State private var models: [AIModelRow] = []
    @State private var working = false
    @State private var finished: AddedConnection?
    @State private var savedOther: OtherAPI?

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Text(title).font(.system(size: 16, weight: .semibold)).foregroundStyle(Pal.ink)
                .padding(.horizontal, 24).padding(.top, 20).padding(.bottom, 12)
            switch step {
            case .list: list
            case .key(let p): keyForm(p)
            case .other(let kind): otherForm(kind)
            }
            Rectangle().fill(Pal.border).frame(height: 1)
            HStack(spacing: 8) {
                if step != .list && finished == nil {
                    SetButton(label: uiText("뒤로")) { step = .list; note = ""; models = [] }
                }
                Spacer()
                switch step {
                case .list:
                    SetButton(label: uiText("닫기")) { done(.none) }.keyboardShortcut(.cancelAction)
                default:
                    if finished == nil { SetButton(label: uiText("취소")) { done(.none) }.keyboardShortcut(.cancelAction) }
                    SetButton(label: finished != nil ? uiText("완료") : savedOther != nil ? uiText("다시 확인하기") : uiText("저장하고 모델 불러오기"), style: .primary) { go() }
                        .keyboardShortcut(.defaultAction)
                        .disabled(working).opacity(working ? 0.4 : 1)
                }
            }
            .padding(.horizontal, 20).padding(.vertical, 12)
        }
        .frame(width: 540)
        .frame(height: step == .list ? 600 : nil)
        .background(Pal.bg)
        .onAppear {
            guard let start, let k = OtherAPIs.kinds.first(where: { $0.id == start }) else { return }
            step = .other(k.id); name = uiText(k.name); url = k.baseURL; key = ""; note = uiText(k.about); noteTone = .neutral; savedOther = nil
        }
    }

    private var title: String {
        switch step {
        case .list: uiText("AI 연결 추가")
        case .key(let p): uiText("%@ 추가", "\(ai.label(p))")
        case .other(let kind): uiText("%@ 추가", "\(OtherAPIs.kinds.first { $0.id == kind }.map { uiText($0.name) } ?? uiText("다른 API"))")
        }
    }

    private struct Pick: Identifiable {
        let id: String
        let letters: String
        var local = false
        let name: String
        let about: String
        let taken: Bool
        let go: () -> Void
    }

    private var groups: [(String, [Pick])] {
        let used = Set(ai.otherAPIs.map(\.kind))
        func builtIn(_ p: String) -> Pick {
            Pick(id: p, letters: ConnectionLetters.of(builtIn: p), name: ai.isChatGPT(p) ? uiText("ChatGPT 계정") : ai.label(p),
                 about: ConnectionLetters.about(builtIn: p), taken: ai.ready(p) || added.contains(p)) {
                if ai.isChatGPT(p) { done(.chatGPT) } else { step = .key(p); key = ""; note = ConnectionLetters.about(builtIn: p); noteTone = .neutral }
            }
        }
        func kind(_ k: OtherAPIs.Kind) -> Pick {
            Pick(id: k.id, letters: ConnectionLetters.of(kind: k.id), local: k.id == "local", name: uiText(k.name), about: uiText(k.about),
                 taken: k.id != "local" && k.id != "custom" && used.contains(k.id)) {
                step = .other(k.id); name = uiText(k.name); url = k.baseURL; key = ""; note = uiText(k.about); noteTone = .neutral; savedOther = nil
            }
        }
        let kinds = OtherAPIs.kinds
        return [
            (uiText("계정 로그인"), ai.builtIns.filter { ai.isChatGPT($0) }.map(builtIn)),
            (uiText("공식 API"), ai.builtIns.filter { !ai.isChatGPT($0) }.map(builtIn) + kinds.filter { $0.id == "gemini" }.map(kind)),
            (uiText("여러 모델, 서드파티"), kinds.filter { !["gemini", "local", "custom"].contains($0.id) }.map(kind)),
            (uiText("직접 연결, 로컬"), kinds.filter { ["local", "custom"].contains($0.id) }.map(kind)),
        ].filter { !$0.1.isEmpty }
    }

    private var list: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 6) {
                Text(uiText("연결할 서비스나 내 컴퓨터의 모델 서버를 고르세요. 키나 주소를 넣으면 모델 목록을 알아서 불러와요."))
                    .font(.system(size: 12.5)).foregroundStyle(Pal.muted).fixedSize(horizontal: false, vertical: true)
                ForEach(groups, id: \.0) { title, picks in
                    SetLabel(text: title).padding(.top, 12).padding(.leading, 2)
                    SetGroup {
                        ForEach(Array(picks.enumerated()), id: \.element.id) { i, pick in
                            if i > 0 { SetHairline() }
                            Button(action: pick.go) {
                                HStack(spacing: 12) {
                                    ProvBadge(letters: pick.letters, local: pick.local, size: 30)
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(pick.name).font(.system(size: 13.5, weight: .semibold)).foregroundStyle(Pal.ink)
                                        Text(pick.about).font(.system(size: 12)).foregroundStyle(Pal.muted).lineLimit(2)
                                    }
                                    Spacer(minLength: 8)
                                    if pick.taken { Text(uiText("추가됨")).font(.system(size: 12)).foregroundStyle(Pal.quiet) }
                                    else { Icon(name: "ic_chevron_right", size: 16, tint: Pal.quiet) }
                                }
                                .padding(.horizontal, 14).padding(.vertical, 10)
                                .contentShape(Rectangle())
                            }
                            .buttonStyle(RowStyle(radius: 0))
                            .disabled(pick.taken)
                            .opacity(pick.taken ? 0.48 : 1)
                            .accessibilityLabel(pick.name + (pick.taken ? uiText(", 추가됨") : ""))
                        }
                    }
                }
            }
            .padding(.horizontal, 24).padding(.bottom, 18)
        }
    }

    private var noteView: some View {
        Text(note).font(.system(size: 12.5))
            .foregroundStyle(noteTone == .danger ? Pal.danger : noteTone == .ok ? Pal.ok : Pal.muted)
            .fixedSize(horizontal: false, vertical: true)
    }

    private func keyForm(_ p: String) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            SetLabel(text: uiText("API 키"))
            SecureField(uiText("%@ 키", "\(ai.label(p))"), text: $key).setField().disabled(finished != nil)
                .accessibilityLabel(uiText("%@ 키", "\(ai.label(p))"))
            noteView.padding(.top, 6)
            ModelPreview(models: models).padding(.top, 6)
        }
        .padding(.horizontal, 24).padding(.bottom, 18)
    }

    private func otherForm(_ id: String) -> some View {
        let kind = OtherAPIs.kinds.first { $0.id == id }
        return VStack(alignment: .leading, spacing: 6) {
            SetLabel(text: uiText("표시 이름"))
            TextField(uiText("연결 이름"), text: $name).setField().disabled(finished != nil)
            SetLabel(text: uiText("API 주소 (Base URL)")).padding(.top, 6)
            TextField("https://.../v1", text: $url).setField(mono: true).disabled(finished != nil)
            SetLabel(text: kind?.needsKey == false ? uiText("인증 토큰 (필요할 때만)") : uiText("API 키")).padding(.top, 6)
            SecureField(kind?.needsKey == false ? uiText("비워 둬도 돼요") : uiText("%@ 키", "\(kind?.name ?? "")"), text: $key).setField().disabled(finished != nil)
            noteView.padding(.top, 6)
            ModelPreview(models: models).padding(.top, 6)
        }
        .padding(.horizontal, 24).padding(.bottom, 18)
    }

    private func go() {
        if let finished { done(finished); return }
        switch step {
        case .list: return
        case .key(let p): saveKey(p)
        case .other(let id): saveOther(id)
        }
    }

    private func saveKey(_ p: String) {
        let typed = key.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !typed.isEmpty else { note = uiText("API 키를 넣어 주세요."); noteTone = .danger; return }
        do { try ai.setKey(typed, for: p) } catch {
            note = AIModel.message(error, fallback: uiText("입력을 확인해 주세요.")); noteTone = .danger; return
        }
        key = ""
        note = uiText("키를 저장했어요. 연결을 확인하고 모델 목록을 불러오는 중이에요."); noteTone = .neutral
        working = true
        Task {
            let result = await ai.catalog(p, refresh: true)
            working = false
            finished = .provider(p)
            models = result.models
            if result.models.isEmpty { note = result.message.isEmpty ? uiText("키는 저장했지만 모델 목록을 불러오지 못했어요.") : result.message; noteTone = .neutral }
            else { note = uiText("연결 확인됨. 모델 %@개를 불러왔어요.", "\(result.models.count)"); noteTone = .ok }
        }
    }

    private func saveOther(_ id: String) {
        guard let kind = OtherAPIs.kinds.first(where: { $0.id == id }) else { return }
        let typed = key.trimmingCharacters(in: .whitespacesAndNewlines)
        var next = savedOther ?? OtherAPI(id: OtherAPIs.newID(), name: uiText(kind.name), baseURL: kind.baseURL, kind: kind.id)
        next.name = name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? uiText(kind.name) : name
        next.baseURL = url
        if savedOther == nil && typed.isEmpty && kind.needsKey && !OtherAPIs.isLocal(url) {
            note = uiText("API 키를 넣어 주세요."); noteTone = .danger; return
        }
        do { try ai.saveOther(next, key: typed) } catch {
            note = AIModel.message(error, fallback: uiText("연결을 저장하지 못했어요.")); noteTone = .danger; return
        }
        let saved = ai.otherAPIs.first { $0.id == next.id } ?? next
        savedOther = saved
        key = ""
        note = uiText("저장했어요. 연결을 확인하고 모델 목록을 불러오는 중이에요."); noteTone = .neutral
        working = true
        Task {
            let result = await ai.otherCatalog(saved)
            working = false
            models = result.models
            if result.models.isEmpty {
                note = result.message.isEmpty ? uiText("모델 목록을 불러오지 못했어요. 주소와 키를 확인해 주세요.") : result.message; noteTone = .danger
            } else {
                finished = .other(saved.id)
                note = uiText("연결 확인됨. 모델 %@개를 불러왔어요.", "\(result.models.count)"); noteTone = .ok
            }
        }
    }
}
