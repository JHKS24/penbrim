import AppKit
import PenLensSync
import SwiftUI
import UniformTypeIdentifiers

@Observable final class PageManagerModel {
    var content: NoteContent
    var position: Int
    var tick = 0

    init(content: NoteContent, position: Int) {
        self.content = content
        self.position = position
    }

    func refresh(_ content: NoteContent?, position: Int) {
        if let content { self.content = content }
        self.position = position
        tick &+= 1
    }
}

struct PageOverview: View {
    let model: PageManagerModel
    let editable: Bool
    let deletable: Bool
    var bookmarks: Set<Int> = []
    let window: CGSize
    let go: (Int) -> Void
    let move: ([Int], Int) -> Void
    let duplicate: ([Int]) -> Void
    let remove: ([Int]) -> Void
    let add: () -> Void
    let close: () -> Void

    enum Size: Int, CaseIterable { case small = 8, medium = 6, large = 4 }

    @State private var size = Size.medium
    @State private var chosen: Int?
    @State private var picking = false
    @State private var picked: Set<Int> = []
    @State private var anchor: Int?
    @State private var insertion: Int?
    @State private var number = ""
    @FocusState private var focused: Bool
    @Environment(\.isEnabled) private var enabled

    private var width: CGFloat { min(1120, window.width - 40) }
    private var cellWidth: CGFloat {
        let columns = CGFloat(size.rawValue)
        return max(60, ((width - 40) - 14 * (columns - 1)) / columns)
    }

    var body: some View {
        let _ = model.tick
        let order = model.content.order
        VStack(spacing: 0) {
            HStack(spacing: 8) {
                Text(uiText("한눈에 보기")).font(.system(size: 17, weight: .bold)).foregroundStyle(Pal.ink)
                    .accessibilityAddTraits(.isHeader)
                Spacer(minLength: 0)
                IconButton(icon: "ic_x", help: uiText("닫기 (Esc)"), box: 36, size: 20, action: close)
            }
            .padding(.leading, 20).padding(.trailing, 14)
            .frame(height: 60)
            head(order)
                .frame(height: 48)
                .padding(.horizontal, 20)
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVGrid(columns: Array(repeating: GridItem(.fixed(cellWidth), spacing: 14), count: size.rawValue),
                              alignment: .leading, spacing: 18) {
                        ForEach(Array(order.enumerated()), id: \.element) { index, slot in
                            cell(index, slot, order).id(slot)
                        }
                    }
                    .padding(.horizontal, 20).padding(.vertical, 4)
                }
                .onAppear { if order.indices.contains(model.position) { proxy.scrollTo(order[model.position], anchor: .center) } }
            }
            .frame(maxHeight: .infinity)
            Rectangle().fill(Pal.border).frame(height: 1).padding(.horizontal, 20)
            foot(order)
                .frame(height: 64)
                .padding(.horizontal, 20)
        }
        .frame(width: width, height: max(320, window.height * 0.91))
        .background(RoundedRectangle(cornerRadius: 16).fill(Pal.paper))
        .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(Pal.border, lineWidth: 1))
        .clipShape(RoundedRectangle(cornerRadius: 16))
        .shadow(color: .black.opacity(0.22), radius: 18, y: 8)
        .focusable()
        .focusEffectDisabled()
        .focused($focused)
        .onKeyPress(.return) {
            guard enabled, !picking else { return .ignored }
            go(target(order) ?? model.position)
            return .handled
        }
        .onAppear { chosen = model.position; focused = true }
        .onChange(of: enabled) { _, on in if on { focused = true } }
        .onChange(of: model.tick) { _, _ in picked.formIntersection(model.content.order) }
        .escCloses("overview", close)
        .accessibilityElement(children: .contain)
        .accessibilityAddTraits(.isModal)
    }

    @ViewBuilder private func head(_ order: [Int]) -> some View {
        HStack(spacing: 8) {
            if picking {
                IconButton(icon: "ic_x", help: uiText("선택 끝내기"), box: 34, size: 18) { stopPicking() }
                Text(picked.isEmpty ? uiText("쪽 선택") : uiText("%@쪽 선택됨", "\(picked.count)"))
                    .font(.system(size: 15, weight: .bold)).foregroundStyle(Pal.ink)
                Spacer(minLength: 0)
                ActionButton(label: uiText(picked.count == order.count ? "pm.none" : "pm.all"), height: 30) {
                    picked = picked.count == order.count ? [] : Set(order)
                }
                if editable {
                    ActionButton(label: uiText("복제"), icon: "ic_copy_plus", height: 30) {
                        let chosen = order.filter(picked.contains)
                        guard !chosen.isEmpty else { return }
                        duplicate(chosen)
                        stopPicking()
                    }
                    .disabled(picked.isEmpty)
                    if deletable {
                        ActionButton(label: uiText("pm.delete"), icon: "ic_trash_2", kind: .danger, height: 30) {
                            let chosen = order.filter(picked.contains)
                            guard !chosen.isEmpty else { return }
                            remove(chosen)
                            stopPicking()
                        }
                        .disabled(picked.isEmpty)
                    }
                }
            } else {
                Text(uiText("전체 %@쪽 / 현재 %@쪽", "\(order.count)", "\(min(model.position + 1, order.count))"))
                    .font(.system(size: 13)).foregroundStyle(Pal.muted).monospacedDigit()
                Spacer(minLength: 0)
                Text(uiText("크기")).font(.system(size: 13)).foregroundStyle(Pal.muted)
                SizeSegments(size: $size)
                if editable { ActionButton(label: uiText("pm.select"), height: 30) { picking = true } }
            }
        }
    }

    private func foot(_ order: [Int]) -> some View {
        let n = (target(order) ?? model.position) + 1
        return HStack(spacing: 10) {
            if editable && !picking {
                ActionButton(label: uiText("새 쪽 추가"), icon: "ic_plus", height: 40, action: add)
                Text(uiText("끌어서 순서를 바꿔요.")).font(.system(size: 13)).foregroundStyle(Pal.muted).lineLimit(1)
            }
            Spacer(minLength: 0)
            TextField(uiText("쪽 번호"), text: $number)
                .textFieldStyle(.plain)
                .font(.pen(14))
                .multilineTextAlignment(.center)
                .frame(width: 72, height: 40)
                .background(RoundedRectangle(cornerRadius: 8).fill(Pal.neutral))
                .onSubmit { jump(order) }
                .accessibilityLabel(uiText("쪽 번호"))
            ActionButton(label: uiText("%@쪽으로 가기", "\(n)"), kind: .primary, height: 40) { jump(order) }
        }
    }

    private func target(_ order: [Int]) -> Int? {
        if let typed = Int(number.trimmingCharacters(in: .whitespaces)), (1...max(1, order.count)).contains(typed) { return typed - 1 }
        return chosen.flatMap { order.indices.contains($0) ? $0 : nil }
    }

    private func jump(_ order: [Int]) {
        if !number.trimmingCharacters(in: .whitespaces).isEmpty, Int(number.trimmingCharacters(in: .whitespaces)).map({ (1...order.count).contains($0) }) != true {
            NSSound.beep(); return
        }
        go(target(order) ?? model.position)
    }

    private func stopPicking() {
        picking = false
        picked = []
        anchor = nil
    }

    @ViewBuilder private func cell(_ index: Int, _ slot: Int, _ order: [Int]) -> some View {
        let on = picked.contains(slot)
        let current = index == model.position
        let thumb = PageThumb(content: model.content, slot: slot, number: index + 1,
                              chosen: picking ? on : index == chosen && !current,
                              marked: bookmarks.contains(slot), current: current, width: cellWidth - 12) {
            click(index, slot, order)
        }
        .simultaneousGesture(TapGesture(count: 2).onEnded { if !picking { go(index) } })
        .overlay(alignment: .topLeading) {
            if picking {
                Icon(name: on ? "ic_square_check" : "ic_square", size: 20, tint: on ? Pal.accent : Pal.quiet)
                    .padding(4)
                    .background(RoundedRectangle(cornerRadius: 7).fill(Pal.glass))
                    .padding(10)
                    .allowsHitTesting(false)
            }
        }
        .overlay(alignment: insertion == index ? .leading : .trailing) {
            if insertion == index || insertion == index + 1 {
                RoundedRectangle(cornerRadius: 1.5).fill(Pal.accent).frame(width: 3)
                    .padding(.vertical, 6).offset(x: insertion == index ? -9 : 9)
                    .allowsHitTesting(false)
            }
        }
        .contextMenu { menu(index, slot, order) }
        if editable {
            thumb
                .onDrag {
                    let chosen = picked.contains(slot) ? order.filter(picked.contains) : [slot]
                    if picking { picked.formUnion(chosen) }
                    let drag = RailDrag(note: model.content.note.id, slots: chosen, source: slot)
                    let item = NSItemProvider()
                    item.registerDataRepresentation(forTypeIdentifier: RailDrag.type.identifier, visibility: .ownProcess) { done in
                        do { done(try JSONEncoder().encode(drag), nil) } catch { done(nil, error) }
                        return nil
                    }
                    return item
                }
                .onDrop(of: [RailDrag.type], delegate: GridDrop(index: index, width: cellWidth, insertion: $insertion) { drag, gap in
                    drop(drag, gap: gap, order: order)
                })
        } else {
            thumb
        }
    }

    private func click(_ index: Int, _ slot: Int, _ order: [Int]) {
        let flags = NSEvent.modifierFlags
        if editable, flags.contains(.shift), let anchor, let start = order.firstIndex(of: anchor) {
            picking = true
            picked = Set(order[min(index, start)...max(index, start)])
        } else if editable, picking || flags.contains(.command) {
            picking = true
            if !picked.insert(slot).inserted { picked.remove(slot) }
            anchor = slot
        } else {
            chosen = index
            number = ""
            anchor = slot
        }
    }

    private func drop(_ drag: RailDrag, gap: Int, order: [Int]) {
        guard drag.note == model.content.note.id else { return }
        let moved = Set(drag.slots)
        var next = order.filter { !moved.contains($0) }
        let at = order.prefix(min(max(0, gap), order.count)).filter { !moved.contains($0) }.count
        next.insert(contentsOf: order.filter(moved.contains), at: at)
        guard next != order else { return }
        move(next, drag.source)
    }

    @ViewBuilder private func menu(_ index: Int, _ slot: Int, _ order: [Int]) -> some View {
        Button(uiText("이 쪽 열기")) { go(index) }
        if editable {
            Divider()
            Button(uiText("맨 앞으로")) { move(moving(slot, to: 0, in: order), slot) }.disabled(index == 0)
            Button(uiText("맨 뒤로")) { move(moving(slot, to: order.count, in: order), slot) }.disabled(index == order.count - 1)
            Divider()
            Button(uiText("복제")) { duplicate([slot]) }
            if deletable { Button(uiText("pm.delete")) { remove([slot]) } }
        }
    }

    private func moving(_ slot: Int, to gap: Int, in order: [Int]) -> [Int] {
        var next = order.filter { $0 != slot }
        next.insert(slot, at: min(max(0, gap), next.count))
        return next
    }
}

private struct SizeSegments: View {
    @Binding var size: PageOverview.Size

    var body: some View {
        HStack(spacing: 2) {
            segment(uiText("작게"), .small)
            segment(uiText("보통"), .medium)
            segment(uiText("크게"), .large)
        }
        .padding(2)
        .background(RoundedRectangle(cornerRadius: 8).fill(Pal.neutral))
        .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Pal.borderSoft, lineWidth: 1))
        .help(uiText("쪽 크기"))
    }

    private func segment(_ label: String, _ value: PageOverview.Size) -> some View {
        let on = size == value
        return Button { size = value } label: {
            Text(label).font(.pen(13, true)).foregroundStyle(on ? Pal.ink : Pal.muted).lineLimit(1)
                .padding(.horizontal, 6)
                .frame(minWidth: 47, minHeight: 28, maxHeight: 28)
                .background(RoundedRectangle(cornerRadius: 6).fill(on ? Pal.paper : .clear))
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("\(uiText("쪽 크기")), \(label)")
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}

struct LastPageLine: View {
    let text: String
    static func view(_ text: String) -> AnyView { AnyView(LastPageLine(text: text)) }
    var body: some View {
        HStack(spacing: 8) {
            Icon(name: "ic_file_text", size: 16, tint: Pal.brim)
            Text(text).font(.system(size: 13, weight: .medium)).foregroundStyle(Pal.ink).monospacedDigit()
        }
        .padding(.horizontal, 12).frame(height: 36)
        .background(RoundedRectangle(cornerRadius: 8).fill(Pal.neutral))
        .padding(.horizontal, 24).padding(.bottom, 8)
    }
}

private struct GridDrop: DropDelegate {
    let index: Int
    let width: CGFloat
    @Binding var insertion: Int?
    let move: (RailDrag, Int) -> Void

    private func gap(_ info: DropInfo) -> Int { index + (info.location.x >= width / 2 ? 1 : 0) }

    func dropUpdated(info: DropInfo) -> DropProposal? {
        insertion = gap(info)
        return DropProposal(operation: .move)
    }
    func dropExited(info: DropInfo) { if insertion == index || insertion == index + 1 { insertion = nil } }
    func performDrop(info: DropInfo) -> Bool {
        let gap = gap(info)
        insertion = nil
        guard let item = info.itemProviders(for: [RailDrag.type]).first else { return false }
        item.loadDataRepresentation(forTypeIdentifier: RailDrag.type.identifier) { data, _ in
            guard let data, let drag = try? JSONDecoder().decode(RailDrag.self, from: data) else { return }
            DispatchQueue.main.async { move(drag, gap) }
        }
        return true
    }
}
