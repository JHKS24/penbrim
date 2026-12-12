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

struct PageManager: View {
    let model: PageManagerModel
    let editable: Bool
    let deletable: Bool
    let go: (Int) -> Void
    let move: ([Int], Int) -> Void
    let duplicate: ([Int]) -> Void
    let remove: ([Int]) -> Void
    let add: () -> Void

    @State private var picking = false
    @State private var picked: Set<Int> = []
    @State private var anchor: Int?
    @State private var insertion: Int?
    @State private var number = ""
    @FocusState private var numberFocused: Bool

    static let cell: CGFloat = 150

    var body: some View {
        let _ = model.tick
        let order = model.content.order
        VStack(spacing: 0) {
            head(order)
                .frame(height: 48)
                .padding(.horizontal, 20)
            Rectangle().fill(Pal.border).frame(height: 1)
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: Self.cell + 12, maximum: Self.cell + 12), spacing: 14)], spacing: 16) {
                        ForEach(Array(order.enumerated()), id: \.element) { index, slot in
                            cell(index, slot, order).id(slot)
                        }
                        if editable && !picking { addCell(order) }
                    }
                    .padding(20)
                }
                .onAppear { if order.indices.contains(model.position) { proxy.scrollTo(order[model.position], anchor: .center) } }
            }
            .frame(minHeight: 320, maxHeight: 560)
        }
        .onChange(of: model.tick) { _, _ in picked.formIntersection(model.content.order) }
    }

    @ViewBuilder private func head(_ order: [Int]) -> some View {
        HStack(spacing: 8) {
            if picking {
                IconButton(icon: "ic_x", help: uiText("선택 끝내기"), box: 36, size: 20) { stopPicking() }
                Text(picked.isEmpty ? uiText("쪽 선택") : uiText("%@쪽 선택됨", "\(picked.count)"))
                    .font(.pen(16, true)).foregroundStyle(Pal.ink)
                Spacer(minLength: 0)
                PenButton(label: uiText(picked.count == order.count ? "pm.none" : "pm.all"), height: 36) {
                    picked = picked.count == order.count ? [] : Set(order)
                }
                if editable {
                    PenButton(label: uiText("복제"), icon: "ic_copy_plus", style: .outline, height: 36) {
                        let chosen = order.filter(picked.contains)
                        guard !chosen.isEmpty else { return }
                        duplicate(chosen)
                        stopPicking()
                    }
                    .disabled(picked.isEmpty).opacity(picked.isEmpty ? 0.45 : 1)
                    if deletable {
                        PenButton(label: uiText("pm.delete"), icon: "ic_trash_2", style: .danger, height: 36) {
                            let chosen = order.filter(picked.contains)
                            guard !chosen.isEmpty else { return }
                            remove(chosen)
                            stopPicking()
                        }
                        .disabled(picked.isEmpty || picked.count >= order.count).opacity(picked.isEmpty || picked.count >= order.count ? 0.45 : 1)
                    }
                }
            } else {
                Text(uiText("%@ / %@쪽", "\(min(model.position + 1, order.count))", "\(order.count)"))
                    .font(.pen(15, true)).foregroundStyle(Pal.muted).monospacedDigit()
                Spacer(minLength: 0)
                TextField(uiText("쪽 번호"), text: $number)
                    .textFieldStyle(.plain)
                    .font(.pen(14))
                    .multilineTextAlignment(.center)
                    .frame(width: 72, height: 34)
                    .background(RoundedRectangle(cornerRadius: 10).fill(Pal.neutral))
                    .focused($numberFocused)
                    .onSubmit { jump(order) }
                PenButton(label: uiText("이동"), style: .outline, height: 34) { jump(order) }
                PenButton(label: uiText("pm.select"), icon: "ic_square_check", height: 34) { picking = true }
            }
        }
    }

    private func jump(_ order: [Int]) {
        guard let n = Int(number.trimmingCharacters(in: .whitespaces)), (1...order.count).contains(n) else {
            NSSound.beep(); return
        }
        go(n - 1)
    }

    private func stopPicking() {
        picking = false
        picked = []
        anchor = nil
    }

    @ViewBuilder private func cell(_ index: Int, _ slot: Int, _ order: [Int]) -> some View {
        let on = picked.contains(slot)
        let thumb = PageThumb(content: model.content, slot: slot, number: index + 1,
                              chosen: picking ? on : index == model.position,
                              marked: model.content.note.bookmarks().contains(slot), width: Self.cell) {
            click(index, slot, order)
        }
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
                .onDrop(of: [RailDrag.type], delegate: GridDrop(index: index, width: Self.cell + 12, insertion: $insertion) { drag, gap in
                    drop(drag, gap: gap, order: order)
                })
        } else {
            thumb
        }
    }

    private func click(_ index: Int, _ slot: Int, _ order: [Int]) {
        let flags = NSEvent.modifierFlags
        if flags.contains(.shift), let anchor, let start = order.firstIndex(of: anchor) {
            picking = true
            picked = Set(order[min(index, start)...max(index, start)])
        } else if picking || flags.contains(.command) {
            picking = true
            if !picked.insert(slot).inserted { picked.remove(slot) }
            anchor = slot
        } else {
            go(index)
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
            if deletable { Button(uiText("pm.delete")) { remove([slot]) }.disabled(order.count <= 1) }
        }
    }

    private func moving(_ slot: Int, to gap: Int, in order: [Int]) -> [Int] {
        var next = order.filter { $0 != slot }
        next.insert(slot, at: min(max(0, gap), next.count))
        return next
    }

    private func addCell(_ order: [Int]) -> some View {
        let aspect: CGFloat = max(0.05, model.content.aspect(slot: order.last ?? 0))
        let height: CGFloat = (Self.cell / aspect).rounded() + 34
        return AddPageCell(height: height, add: add)
    }
}

private struct AddPageCell: View {
    let height: CGFloat
    let add: () -> Void

    var body: some View {
        VStack(spacing: 0) {
            sheet.frame(maxWidth: .infinity, maxHeight: .infinity)
            Color.clear.frame(height: 20)
        }
        .padding(6)
        .frame(height: height)
        .contentShape(Rectangle())
        .modifier(RowPlate(radius: 10))
        .onTapGesture(perform: add)
        .accessibilityElement(children: .ignore)
        .accessibilityAddTraits(.isButton)
        .accessibilityLabel(uiText("pm.add"))
        .accessibilityAction { add() }
        .help(uiText("pm.add"))
    }

    private var sheet: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 4).fill(Pal.paper)
            RoundedRectangle(cornerRadius: 4).strokeBorder(Pal.border, lineWidth: 1)
            Icon(name: "ic_plus", size: 26, tint: Pal.muted)
        }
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
