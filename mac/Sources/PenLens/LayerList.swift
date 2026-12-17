import PenLensSync
import SwiftUI

@MainActor @Observable
final class LayerListModel {
    @ObservationIgnored weak var stack: EditablePageStack?
    private(set) var page = 0
    private(set) var slot: Int?
    private(set) var items: [PageLayers.Item] = []
    private(set) var locked: Set<String> = []

    init(stack: EditablePageStack?) {
        self.stack = stack
        reload()
    }

    func reload() {
        guard let stack, let slot = stack.currentSlot else { items = []; return }
        self.slot = slot
        page = (stack.content.order.firstIndex(of: slot) ?? 0) + 1
        items = stack.layers(slot: slot)
        locked = Set(items.compactMap(\.id).filter { stack.layerLocked($0) })
    }

    func select(_ item: PageLayers.Item) {
        guard let slot else { return }
        stack?.selectLayer(item, slot: slot)
    }

    func toggleLock(_ id: String) {
        stack?.setLayerLocked(id, !locked.contains(id))
        reload()
    }

    func reorder(_ id: String, front: Bool) {
        guard let slot else { return }
        stack?.reorderLayerPicture(id, slot: slot, front: front)
        reload()
    }

    static func kind(_ item: PageLayers.Item) -> String {
        switch item.kind {
        case .note: uiText("메모지")
        case .ink: uiText("필기")
        case .text, .math: uiText("글상자")
        case .body: uiText("본문")
        case .picture: uiText("그림")
        }
    }

    static func name(_ item: PageLayers.Item) -> String {
        switch item.kind {
        case .note, .text: item.name.isEmpty ? uiText("글상자") : item.name
        case .ink: uiText("필기 %@획", "\(item.number)")
        case .math: uiText("수식")
        case .body: uiText("본문 글")
        case .picture: uiText("그림 %@", "\(item.number)")
        }
    }
}

struct LayerCard: View {
    let model: LayerListModel
    let close: () -> Void

    var body: some View {
        PopCard(title: uiText("층 목록"), width: 416, done: close) {
            VStack(alignment: .leading, spacing: 0) {
                Text(uiText("%@쪽에서 앞에 있는 순서예요.", "\(model.page)"))
                    .font(.system(size: 13)).foregroundStyle(Pal.muted)
                    .padding(.top, -6).padding(.bottom, 14)
                if model.items.isEmpty {
                    Rectangle().fill(Pal.border).frame(height: 1)
                    Text(uiText("이 쪽에 놓인 것이 없어요.")).font(.system(size: 14)).foregroundStyle(Pal.muted)
                        .padding(.vertical, 16)
                } else {
                    ScrollView {
                        VStack(spacing: 0) {
                            ForEach(Array(model.items.enumerated()), id: \.offset) { _, item in
                                Rectangle().fill(Pal.border).frame(height: 1)
                                row(item)
                            }
                        }
                    }
                    .scrollIndicators(.automatic)
                    .frame(maxHeight: 380)
                    .fixedSize(horizontal: false, vertical: true)
                }
            }
        }
    }

    @ViewBuilder private func row(_ item: PageLayers.Item) -> some View {
        let lockable = item.kind == .text || item.kind == .math || item.kind == .picture
        HStack(spacing: 0) {
            Text(LayerListModel.kind(item)).font(.system(size: 13, weight: .medium)).foregroundStyle(Pal.brim)
                .frame(width: 90, alignment: .leading)
            Text(LayerListModel.name(item)).font(.system(size: 14, weight: .medium)).foregroundStyle(Pal.ink)
                .lineLimit(1).truncationMode(.tail)
            Spacer(minLength: 8)
            if lockable, let id = item.id {
                let on = model.locked.contains(id)
                IconButton(icon: on ? "ic_lock" : "ic_lock_open", help: on ? uiText("edit.unlock") : uiText("edit.lock"),
                           selected: on, box: 30, size: 16) { model.toggleLock(id) }
            }
        }
        .padding(.leading, 4)
        .frame(minHeight: 48)
        .contentShape(Rectangle())
        .modifier(RowPlate(radius: 8))
        .onTapGesture { model.select(item) }
        .accessibilityElement(children: .contain)
        .accessibilityAddTraits(.isButton)
        .accessibilityLabel(LayerListModel.kind(item) + " " + LayerListModel.name(item))
        .contextMenu {
            if item.kind == .picture, let id = item.id {
                Button(uiText("맨 앞으로")) { model.reorder(id, front: true) }
                Button(uiText("맨 뒤로")) { model.reorder(id, front: false) }
            }
        }
    }
}
