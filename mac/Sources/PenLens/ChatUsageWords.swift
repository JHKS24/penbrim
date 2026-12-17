import Foundation
import PenLensSync

struct ChatTotals {
    let counted: [ChatUsage]
    let input: Int64
    let cached: Int64
    let output: Int64
    let billed: Double
    let plan: Double
    let hasBilled: Bool
    let hasPlan: Bool
    let unpriced: [String]
    let last: ChatUsage?

    init(_ turns: [ChatTurn]) {
        counted = turns.compactMap(\.usage)
        input = counted.reduce(0) { $0 + $1.input }
        cached = counted.reduce(0) { $0 + $1.cached }
        output = counted.reduce(0) { $0 + $1.output }
        let priced = counted.compactMap { u in u.dollars.map { (u, $0) } }
        billed = priced.filter { !$0.0.plan }.reduce(0) { $0 + $1.1 }
        plan = priced.filter { $0.0.plan }.reduce(0) { $0 + $1.1 }
        hasBilled = priced.contains { !$0.0.plan }
        hasPlan = priced.contains { $0.0.plan }
        var seen = Set<String>()
        unpriced = counted.filter { $0.dollars == nil }.map(\.model).filter { seen.insert($0).inserted }
        last = turns.last { $0.usage != nil }?.usage
    }

    var cacheRate: Double { input > 0 ? Double(cached) / Double(input) : 0 }
}

@MainActor enum UsageWords {
    static func tokens(_ n: Int64) -> String {
        switch n {
        case 1_000_000...: String(format: "%.2fM", Double(n) / 1e6)
        case 10_000...: String(format: "%.0fk", Double(n) / 1e3)
        case 1_000...: String(format: "%.1fk", Double(n) / 1e3)
        default: "\(n)"
        }
    }

    static func money(_ d: Double) -> String {
        if d <= 0 { return "$0" }
        if d < 0.01 { return String(format: "$%.4f", d) }
        if d < 1 { return String(format: "$%.3f", d) }
        return String(format: "$%.2f", d)
    }

    static func percent(_ rate: Double) -> String { String(format: "%.0f%%", rate * 100) }

    private static func grouped(_ n: Int) -> String {
        let format = NumberFormatter()
        format.numberStyle = .decimal
        format.locale = Locale(identifier: "en_US")
        return format.string(from: NSNumber(value: n)) ?? "\(n)"
    }

    static func line(_ u: ChatUsage) -> String {
        let counts = uiText("입력 %1$@ (캐시 %2$@), 출력 %3$@ 토큰", tokens(u.input), percent(u.cacheRate), tokens(u.output))
        let cost: String
        if let price = u.dollars { cost = u.plan ? uiText("API 환산 %@", money(price)) : money(price) }
        else { cost = uiText("가격표에 없는 모델") }
        return counts + ", " + cost
    }

    static func contextWords(_ sum: ChatTotals, window: Int?) -> String {
        guard let last = sum.last else { return uiText("맥락과 비용") }
        return window.map { uiText("맥락 %1$@ / %2$@", tokens(last.input), tokens(Int64($0))) } ?? uiText("맥락 %@", tokens(last.input))
    }

    static func costWords(_ sum: ChatTotals) -> String {
        sum.hasBilled || sum.hasPlan ? money(sum.billed + sum.plan) : uiText("이 대화 비용")
    }

    static func contextLines(_ sum: ChatTotals, window: Int?) -> [String] {
        var lines: [String] = []
        if let last = sum.last {
            lines.append(uiText("마지막 질문이 보낸 양: %1$@ 토큰 (그중 캐시 %2$@)", tokens(last.input), percent(last.cacheRate)))
            if let window, window > 0 {
                lines.append(uiText("모델 한도 %1$@ 토큰 중 %2$@", tokens(Int64(window)), percent(Double(last.input) / Double(window))))
            } else {
                lines.append(uiText("이 모델의 한도는 모델 목록이 알려 주지 않았어요."))
            }
        } else {
            lines.append(uiText("아직 토큰 수를 받은 답이 없어요. 질문하고 나면 보여요."))
        }
        lines.append(uiText("다음 질문에는 앞 대화와 그 답이 더해져요. 길어지면 아래의 요약해서 새 대화로를 쓰세요."))
        return lines
    }

    static func costLines(_ sum: ChatTotals) -> [String] {
        guard !sum.counted.isEmpty else { return [uiText("비용을 셀 답이 아직 없어요.")] }
        var lines = [uiText("답 %1$@개, 입력 %2$@, 출력 %3$@ 토큰", "\(sum.counted.count)", tokens(sum.input), tokens(sum.output)),
                     uiText("캐시율 %1$@ (입력 중 %2$@ 토큰을 캐시에서 읽음)", percent(sum.cacheRate), tokens(sum.cached))]
        if sum.hasBilled { lines.append(uiText("API 키 사용분: %@", money(sum.billed))) }
        if sum.hasPlan { lines.append(uiText("ChatGPT 플랜 답의 API 환산: %@ (플랜이라 따로 청구되지 않아요)", money(sum.plan))) }
        if !sum.unpriced.isEmpty { lines.append(uiText("가격표에 없어 뺀 모델: %@", sum.unpriced.joined(separator: ", "))) }
        lines.append(uiText("공개 가격표(%@ 확인) 기준 추산이에요. 실제 청구는 각 회사의 사용량 페이지가 기준이에요.", APIPrices.checked))
        return lines
    }

    static func limitLines(pdfLimit: Int?, pdfPages: Int?, window: Int?, webLimit: Int?) -> [String] {
        var lines = [uiText("질문: %@자까지", grouped(ChatConversations.questionLimit)),
                     uiText("노트 글(보이는 쪽, 글상자, 글자 읽기): %@자까지", grouped(ChatConversations.contextLimit)),
                     uiText("앞 대화: 대화는 모두 남아요. 질문에는 최근 대화를 이 모델에 맞춰 %1$@토큰 안쪽까지 함께 보내고, 넘친 앞부분은 짧게 줄여 맨 앞에 붙여요. 캐시가 깨지지 않게 오래된 것부터 %2$@개씩 묶어 빼요. 답은 하나에 11,000자까지",
                            grouped(ChatHistory.budget(window: window)), "\(ChatHistory.blockSize)"),
                     uiText("체크한 메모: 합쳐서 %@자까지", grouped(ChatConversations.memoBudget))]
        if let pdfLimit {
            lines.append(uiText("노트 PDF와 첨부 PDF: %1$@쪽, 합쳐서 %2$@MB까지. 노트가 더 크면 묻는 쪽을 가운데 두고 앞뒤 쪽만 담아 보내요",
                                "\(pdfPages ?? ChatLimits.pdfPages)", "\(pdfLimit)"))
        }
        lines.append(uiText("첨부: 사진 %1$@장(긴 변 %2$@px로 줄임), 파일 %3$@개, 텍스트 파일은 %4$@자까지",
                            "\(ChatLimits.pictures)", "\(ChatLimits.pictureEdge)", "\(ChatLimits.files)", grouped(ChatLimits.textCharacters)))
        if let webLimit { lines.append(uiText("웹 검색: 답 하나에 %@번까지", "\(webLimit)")) }
        return lines
    }

    static func attachAbout(_ kind: ChatAttachment.Kind) -> String {
        switch kind {
        case .picture: uiText("이 질문에만 함께 가요. 긴 변을 2048px로 줄여 보내요.")
        case .pdf: uiText("이 질문에만 함께 가요. AI가 쪽마다 글과 그림을 읽어요.")
        case .text: uiText("이 질문에만 함께 가요. 글 전체가 질문 뒤에 붙어요.")
        }
    }
}

enum AttachmentCopies {
    private static var folder: URL { FileManager.default.temporaryDirectory.appending(path: "PenLens-attach") }

    static func copy(_ url: URL, kind: ChatAttachment.Kind) throws -> ChatAttachment {
        let name = url.lastPathComponent
        let limit = switch kind { case .picture: 40; case .pdf: 30; case .text: 2 }
        let size = (try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
        guard size > 0 else { throw ChatProblem(.cht001, "\(name)") }
        guard size <= limit * 1024 * 1024 else { throw ChatProblem(.cht002, "\(name)", "\(limit)") }
        sweep()
        let place = folder.appending(path: UUID().uuidString)
        do {
            try FileManager.default.createDirectory(at: place, withIntermediateDirectories: true)
            let copy = place.appending(path: name)
            try FileManager.default.copyItem(at: url, to: copy)
            return ChatAttachment(name: name, kind: kind, url: copy)
        } catch {
            ErrorLog.attempt("chat.usage.temp") { try FileManager.default.removeItem(at: place) }
            throw ChatProblem(.cht001, "\(name)")
        }
    }

    private static func sweep() {
        let dayAgo = Date().addingTimeInterval(-86_400)
        let items = (try? FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: [.contentModificationDateKey])) ?? []
        for item in items where ((try? item.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast) < dayAgo {
            ErrorLog.attempt("chat.usage.temp") { try FileManager.default.removeItem(at: item) }
        }
    }
}
