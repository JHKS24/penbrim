import AppKit
import PenLensSync
import SwiftUI

enum BrimWords {
    static func summary(_ plan: BrimPlan) -> String {
        let parts = plan.summary.map(part)
        let head = plan.fellBack ? uiText("고른 부분이 없어 현재 쪽으로") + ", " : ""
        if parts.isEmpty { return head + uiText("질문만") }
        var whole = false
        if case .wholeNote = plan.summary.first { whole = true }
        if parts.count == 1, plan.attachments == 0, plan.memos == 0, !plan.history, !whole {
            return head + uiText("%@만", parts[0])
        }
        return head + parts.joined(separator: ", ")
    }

    static func part(_ part: BrimPlan.Part) -> String {
        switch part {
        case .page(let n): uiText("%@쪽", "\(n)")
        case .selection(let n): uiText("%@쪽에서 고른 부분", "\(n)")
        case .pageNumber(let n): uiText("노트 이름과 %@쪽 번호", "\(n)")
        case .pages: uiText("보이는 화면")
        case .wholeNote: uiText("노트 전체")
        case .reference(let name): name
        case .attachments(let n): uiText("첨부 %@개", "\(n)")
        case .memos(let n): uiText("메모 %@개", "\(n)")
        case .history: uiText("이전 대화")
        }
    }

    static func placeholder(_ plan: BrimPlan) -> String {
        switch plan.used {
        case .note: uiText("브림에게 이 노트를 물어보세요")
        case .selection: uiText("브림에게 고른 부분을 물어보세요")
        case .page: uiText("브림에게 이 쪽을 물어보세요")
        }
    }

    static func consent(_ item: ChatConsent.Item) -> String {
        switch item {
        case .image(let label): uiText("%@ 이미지 (필기 포함)", label)
        case .noImage: uiText("이미지 없음")
        case .noteInfo(let folder): folder ? uiText("노트 이름, 폴더 이름, 쪽 수, 보는 쪽, 글상자 글") : uiText("노트 이름, 쪽 수, 보는 쪽, 글상자 글")
        case .nameAndPage: uiText("노트 이름과 쪽 번호")
        case .pageText: uiText("이 쪽의 글자 줄과 글상자 글")
        case .wholeNote: uiText("노트 전체 PDF (필기 포함)")
        case .history: uiText("이 대화의 앞 질문과 답")
        case .memos: uiText("체크한 메모")
        case .web: uiText("웹 검색 허용")
        case .pagePlaces: uiText("이 쪽의 글자 줄과 위치, 필기 위치, 글상자 글")
        case .lecture: uiText("이 쪽과 맞는 강의 녹취 대목")
        case .tutorLog: uiText("이 노트의 앞선 과외 질문과 답")
        case .tutorMemory: uiText("과외 기억")
        }
    }

    static func basis(_ basis: BrimBasis) -> String {
        switch basis {
        case .page(let n): uiText("%@쪽을 바탕으로", "\(n)")
        case .selection(let n): uiText("%@쪽에서 고른 부분을 바탕으로", "\(n)")
        case .pages(let list):
            list.count > 1 ? uiText("%1$@-%2$@쪽을 바탕으로", "\(list.first!)", "\(list.last!)") : uiText("%@쪽을 바탕으로", "\(list.first ?? 1)")
        case .wholeNote: uiText("노트 전체를 바탕으로")
        case .reference: uiText("고른 그림을 바탕으로")
        }
    }

    static func pages(_ visible: [Int], at page: Int) -> String {
        let shown = visible.isEmpty ? [page] : visible
        return shown.count > 1 ? uiText("%1$@, %2$@쪽", "\(shown.first!)", "\(shown.last!)") : uiText("%@쪽", "\(shown.first!)")
    }
}

struct BrimPageCard: View {
    let picture: CGImage?
    let name: String
    let pages: String
    let scope: String
    let change: () -> Void

    var body: some View {
        HStack(spacing: 14) {
            Group {
                if let picture {
                    Image(decorative: picture, scale: 1).resizable().interpolation(.medium).aspectRatio(contentMode: .fill)
                } else {
                    Pal.neutral
                }
            }
            .frame(width: 76, height: 84)
            .clipShape(RoundedRectangle(cornerRadius: 4))
            .overlay(RoundedRectangle(cornerRadius: 4).strokeBorder(Pal.border, lineWidth: 1))
            .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 4) {
                Text(name).font(.pen(15, true)).foregroundStyle(Pal.ink).lineLimit(2).truncationMode(.tail)
                Text(pages).font(.pen(13)).foregroundStyle(Pal.muted).lineLimit(1)
                Button(action: change) {
                    Text(scope).font(.pen(12, true)).foregroundStyle(Pal.brim).lineLimit(2)
                        .multilineTextAlignment(.leading).contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .help(uiText("함께 보낼 내용 바꾸기"))
                .padding(.top, 4)
            }
            Spacer(minLength: 0)
        }
        .padding(14)
        .frame(maxWidth: .infinity, minHeight: 112, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 12).fill(Pal.paper))
        .accessibilityElement(children: .contain)
    }
}

struct BrimAnswerHead: View {
    let basis: String?

    var body: some View {
        HStack(spacing: 8) {
            BrimMark(size: 20)
            Text(uiText("브림")).font(.pen(14, true)).foregroundStyle(Pal.brim)
            if let basis { Text(basis).font(.pen(12)).foregroundStyle(Pal.muted).lineLimit(1).truncationMode(.tail) }
        }
        .frame(height: 26)
        .accessibilityElement(children: .combine)
    }
}

struct BrimWaiting: View {
    let status: String
    let stop: (() -> Void)?

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                BrimMark(size: 18)
                Text(uiText("브림이 답변을 준비 중이에요")).font(.pen(15, true)).foregroundStyle(Pal.brim)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if !status.isEmpty {
                Text(status).font(.pen(13)).foregroundStyle(Pal.muted).fixedSize(horizontal: false, vertical: true)
            }
            if let stop {
                ActionButton(label: uiText("중지"), help: uiText("답 멈추기 (⌘.)"), action: stop).padding(.top, 4)
            }
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 9).fill(Pal.paper))
        .overlay(RoundedRectangle(cornerRadius: 9).strokeBorder(Pal.border, lineWidth: 1))
        .accessibilityElement(children: .contain)
    }
}

struct BrimFailure: View {
    let reason: String
    let note: String?
    let retry: (() -> Void)?
    let signIn: (() -> Void)?

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                Image(systemName: "exclamationmark.triangle").font(.system(size: 15)).foregroundStyle(Pal.danger)
                    .accessibilityHidden(true)
                Text(uiText("답변을 받지 못했어요")).font(.pen(15, true)).foregroundStyle(Pal.danger)
            }
            Text(coded: reason).font(.pen(13)).foregroundStyle(Pal.muted).textSelection(.enabled)
                .fixedSize(horizontal: false, vertical: true)
            if let note { Text(note).font(.pen(13)).foregroundStyle(Pal.muted).fixedSize(horizontal: false, vertical: true) }
            if retry != nil || signIn != nil {
                HStack(spacing: 8) {
                    if let signIn { ActionButton(label: uiText("다시 로그인"), kind: .primary, action: signIn) }
                    if let retry { ActionButton(label: uiText("다시 시도"), icon: "ic_refresh_cw", kind: signIn == nil ? .primary : .normal, action: retry) }
                }
                .padding(.top, 4)
            }
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 9).fill(Pal.failFill))
        .overlay(RoundedRectangle(cornerRadius: 9).strokeBorder(Pal.failEdge, lineWidth: 1))
        .accessibilityElement(children: .contain)
    }
}

struct BrimScopeRow: View {
    let title: String
    let detail: String
    let chosen: Bool
    var dim = false
    var enabled = true
    var reason: String? = nil
    let pick: () -> Void

    var body: some View {
        Button(action: pick) {
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 8) {
                    Text(verbatim: "\(title)  /  \(detail)").font(.pen(13, chosen)).foregroundStyle(chosen ? Pal.brim : Pal.muted)
                        .lineLimit(1).truncationMode(.tail)
                    Spacer(minLength: 6)
                    if chosen { Icon(name: "ic_check", size: 16, tint: Pal.brim) }
                }
                if let reason { Text(reason).font(.pen(11.5)).foregroundStyle(Pal.quiet).lineLimit(2) }
            }
            .padding(.horizontal, 12).padding(.vertical, 8)
            .frame(maxWidth: .infinity, minHeight: 42, alignment: .leading)
            .background(RoundedRectangle(cornerRadius: 7).fill(chosen ? Pal.active : Pal.neutral))
            .opacity(dim ? 0.55 : 1)
            .contentShape(RoundedRectangle(cornerRadius: 7))
        }
        .buttonStyle(PressStyle(radius: 7))
        .disabled(!enabled)
        .accessibilityLabel("\(title), \(detail)" + (reason.map { ", " + $0 } ?? ""))
        .accessibilityAddTraits(chosen ? .isSelected : [])
    }
}

struct BrimPill: View {
    let label: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Text(label).font(.pen(12, true)).foregroundStyle(Pal.muted).lineLimit(1)
                .padding(.horizontal, 12).frame(height: 28)
                .background(Capsule().fill(Pal.neutral))
                .contentShape(Capsule())
        }
        .buttonStyle(PressStyle(radius: 14))
    }
}

struct FlowRows: Layout {
    var spacing: CGFloat = 6
    var lineSpacing: CGFloat = 6

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width ?? .infinity
        let rows = arrange(subviews, width: width)
        let height = rows.map(\.height).reduce(0, +) + lineSpacing * CGFloat(max(0, rows.count - 1))
        let used = rows.map(\.width).max() ?? 0
        return CGSize(width: proposal.width ?? used, height: height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var y = bounds.minY
        for row in arrange(subviews, width: bounds.width) {
            var x = bounds.minX
            for index in row.items {
                let size = subviews[index].sizeThatFits(.unspecified)
                subviews[index].place(at: CGPoint(x: x, y: y), proposal: ProposedViewSize(size))
                x += size.width + spacing
            }
            y += row.height + lineSpacing
        }
    }

    private struct Row { var items: [Int] = []; var width: CGFloat = 0; var height: CGFloat = 0 }

    private func arrange(_ subviews: Subviews, width: CGFloat) -> [Row] {
        var rows: [Row] = []
        var row = Row()
        for index in subviews.indices {
            let size = subviews[index].sizeThatFits(.unspecified)
            let needed = row.items.isEmpty ? size.width : row.width + spacing + size.width
            if !row.items.isEmpty && needed > width {
                rows.append(row)
                row = Row()
            }
            row.width = row.items.isEmpty ? size.width : row.width + spacing + size.width
            row.height = max(row.height, size.height)
            row.items.append(index)
        }
        if !row.items.isEmpty { rows.append(row) }
        return rows
    }
}

struct BrimMenuButton: View {
    let icon: String
    let help: String
    let menu: (CGRect) -> MenuSpec
    @Environment(Overlays.self) private var overlays
    @State private var frame: CGRect = .zero

    var body: some View {
        IconButton(icon: icon, help: help, tint: Pal.muted, box: 36, size: 16) { overlays.show(menu(frame)) }
            .anchor($frame)
    }
}
