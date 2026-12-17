import AppKit
import PenLensSync
import SwiftUI

struct LibrarySidebar: View {
    @Environment(AppModel.self) private var model
    @Environment(AIModel.self) private var ai
    @Environment(Favorites.self) private var favorites
    @Environment(\.libraryFlows) private var flows
    @Environment(\.panelWindow) private var panelWindow
    @Environment(Overlays.self) private var overlays
    @Environment(\.titleInset) private var titleInset
    @Binding var shelf: String
    let onPick: () -> Void
    let openNote: (LocalNote) -> Void
    @State private var open = Set(UserDefaults.standard.stringArray(forKey: "library-folders-open") ?? [])
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var countMemo = Memo<CountKey, Counts>()

    private struct CountKey: Equatable {
        let notes: [LocalNote]
        let tags: [String: [String]]
        let favorites: Set<String>
    }

    private struct Counts {
        let favorites: Int
        let loose: Int
        let folders: [String: Int]
        let tags: [(name: String, count: Int)]
    }

    private var counts: Counts {
        let key = CountKey(notes: model.notes, tags: model.noteTags, favorites: favorites.ids)
        return countMemo.value(key) {
            Counts(favorites: key.notes.filter { key.favorites.contains($0.id) }.count,
                   loose: key.notes.filter { $0.folder.isEmpty }.count,
                   folders: FolderPath.counts(key.notes.map(\.folder)),
                   tags: LibraryTags.counts(notes: key.notes, tags: key.tags))
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 0) {
                Icon(name: "ic_feather", size: 20, tint: Pal.brim)
                    .frame(width: 30, height: 30)
                    .background(RoundedRectangle(cornerRadius: 8).fill(Pal.neutral))
                    .padding(.leading, 4)
                Text(verbatim: "Penbrim").font(.system(size: 17, weight: .bold)).foregroundStyle(Pal.ink).lineLimit(1).padding(.leading, 10)
                Spacer(minLength: 0)
                IconButton(icon: "ic_settings", help: uiText("set.title") + " (⌘,)", box: 36, size: 20) { overlays.openSettings() }
            }
            .frame(height: 50)
            .padding(.top, 10 + titleInset)
            ScrollView {
                VStack(spacing: 0) {
                    heading(uiText("보관함"))
                    row(Shelf.all, icon: "ic_library_big", title: uiText("library.all"), count: model.notes.count)
                    row(Shelf.recent, icon: "ic_history", title: uiText("library.recent"), count: nil)
                    row(Shelf.favorites, icon: "ic_star", title: uiText("library.favorites"), count: counts.favorites)
                    row(Shelf.trash, icon: "ic_trash_2", title: uiText("library.trash"), count: model.trashed.isEmpty ? nil : model.trashed.count)
                    action(icon: "ic_brim", title: uiText("library.ai_chats")) {
                        ConversationSheet.show(space: nil, ai: ai, model: model, window: panelWindow, overlays: overlays, openNote: openNote)
                    }
                    folderSection
                    tagSection
                }
                .padding(.bottom, 12)
            }
            .scrollIndicators(.automatic)
            DriveBox().padding(.top, 8)
        }
        .padding(.leading, SidebarRow.left).padding(.trailing, SidebarRow.right)
        .padding(.bottom, 14)
        .background(Pal.rail)
        .onAppear { reveal(shelf) }
        .onChange(of: shelf) { _, now in reveal(now) }
    }

    private func heading(_ title: String, top: CGFloat = 14) -> some View {
        Text(title).font(.system(size: 11, weight: .bold)).foregroundStyle(Pal.quiet)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.leading, 10).padding(.top, top).padding(.bottom, 4)
            .accessibilityAddTraits(.isHeader)
    }

    @ViewBuilder private var folderSection: some View {
        HStack(spacing: 0) {
            Text(uiText("library.folder_heading")).font(.system(size: 11, weight: .bold)).foregroundStyle(Pal.quiet)
                .padding(.leading, 10)
                .accessibilityAddTraits(.isHeader)
            Spacer(minLength: 0)
            IconButton(icon: "ic_folder_plus", help: uiText("library.add_folder"), box: 36, size: 20) { flows?.addFolder(in: "") }
        }
        .frame(height: 36)
        .padding(.top, 18)
        let counts = self.counts.folders
        let tree = model.folderTree
        let parents = Set(tree.map(FolderPath.parent).filter { !$0.isEmpty })
        ForEach(tree.filter(shown), id: \.self) { folder in
            row(folder, icon: "ic_folder", title: FolderPath.name(folder), count: counts[folder] ?? 0,
                indent: min(FolderPath.depth(folder), 4), cloud: model.driveMarks.folders.contains(folder),
                fold: parents.contains(folder) ? open.contains(folder) : nil)
                .contextMenu { FolderMenu(path: folder) }
                .dropNotes(into: folder)
        }
        let loose = self.counts.loose
        if loose > 0 || !tree.isEmpty {
            row(Shelf.folders, icon: "ic_files", title: uiText("폴더 없는 노트"), count: loose)
                .dropNotes(into: "")
        }
    }

    @ViewBuilder private var tagSection: some View {
        let tags = counts.tags
        if !tags.isEmpty {
            heading(uiText("태그"), top: 14)
            ForEach(tags, id: \.name) { tag in
                row(Shelf.tag(tag.name), dot: Pal.tagDot(tag.name, model.tagColors), title: tag.name, count: tag.count)
                    .contextMenu {
                        Button(uiText("c.rename")) { flows?.renameTag(tag.name) }
                        Divider()
                        Button(uiText("태그 지우기"), role: .destructive) { flows?.removeTag(tag.name) }
                    }
            }
        }
    }

    private func row(_ value: String, icon: String? = nil, dot: Color? = nil, title: String, count: Int?, indent: Int = 0,
                     cloud: Bool = false, fold: Bool? = nil) -> some View {
        let active = shelf == value
        let lead = SidebarRow.lead + 16 * CGFloat(indent)
        return Button {
            shelf = value
            onPick()
        } label: {
            rowLabel(icon: icon, dot: dot, title: title, count: count, active: active, lead: lead, cloud: cloud)
        }
        .buttonStyle(SideRowStyle(selected: active))
        .accessibilityLabel(title + (count.map { ", \($0)" } ?? "") + (cloud ? ", " + uiText("drive.mark") : ""))
        .accessibilityAddTraits(active ? .isSelected : [])
        .overlay(alignment: .leading) {
            if let fold {
                Button { toggle(value) } label: {
                    Icon(name: "ic_chevron_down", size: 14, tint: Pal.quiet)
                        .rotationEffect(.degrees(fold ? 0 : -90))
                        .frame(width: 22, height: 36)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .padding(.leading, lead - 22)
                .help(fold ? uiText("접기 (Option: 안쪽 폴더까지)") : uiText("펼치기 (Option: 안쪽 폴더까지)"))
                .accessibilityLabel(uiText(fold ? "%@ 접기" : "%@ 펼치기", title))
            }
        }
    }

    private func action(icon: String, title: String, run: @escaping () -> Void) -> some View {
        Button(action: run) {
            rowLabel(icon: icon, dot: nil, title: title, count: nil, active: false, lead: SidebarRow.lead, cloud: false)
        }
        .buttonStyle(SideRowStyle(selected: false))
        .accessibilityLabel(title)
    }

    private func rowLabel(icon: String?, dot: Color?, title: String, count: Int?, active: Bool, lead: CGFloat, cloud: Bool) -> some View {
        HStack(spacing: 0) {
            Group {
                if let icon {
                    Icon(name: icon, size: 20, tint: active ? Pal.brim : Pal.muted)
                } else if let dot {
                    RoundedRectangle(cornerRadius: 2).fill(dot).frame(width: 10, height: 10)
                }
            }
            .frame(width: SidebarRow.icon, height: SidebarRow.icon)
            Text(title).font(.system(size: SidebarRow.titleSize, weight: active ? .semibold : .regular))
                .foregroundStyle(active ? Pal.brim : Pal.ink).lineLimit(1).truncationMode(.middle)
                .padding(.leading, SidebarRow.gap)
            Spacer(minLength: SidebarRow.space)
            if cloud { Icon(name: "ic_cloud", size: 14, tint: Pal.quiet).padding(.trailing, 6) }
            if let count { CountPill(count: count) }
        }
        .padding(.leading, lead).padding(.trailing, SidebarRow.end)
        .frame(height: 36)
        .contentShape(Rectangle())
    }

    private func shown(_ folder: String) -> Bool {
        var above = FolderPath.parent(folder)
        while !above.isEmpty {
            if !open.contains(above) { return false }
            above = FolderPath.parent(above)
        }
        return true
    }

    private func reveal(_ folder: String) {
        guard Shelf.isFolder(folder) else { return }
        var above = FolderPath.parent(folder), more = open
        while !above.isEmpty { more.insert(above); above = FolderPath.parent(above) }
        if more != open { open = more; save() }
    }

    private func toggle(_ folder: String) {
        let opening = !open.contains(folder)
        var next = open
        let inside = NSEvent.modifierFlags.contains(.option) ? model.folderTree.filter { $0.hasPrefix(folder + "/") } : []
        for f in [folder] + inside { if opening { next.insert(f) } else { next.remove(f) } }
        withAnimation(reduceMotion ? nil : .easeOut(duration: 0.16)) { open = next }
        save()
    }

    private func save() {
        let tree = Set(model.folderTree)
        UserDefaults.standard.set(open.filter(tree.contains).sorted(), forKey: "library-folders-open")
    }
}

struct CountPill: View {
    let count: Int
    var body: some View {
        Text("\(count)").font(.system(size: SidebarRow.countSize, weight: .bold)).foregroundStyle(Pal.muted)
            .padding(.horizontal, SidebarRow.countPad).frame(minWidth: SidebarRow.countWidth, minHeight: 18)
            .background(RoundedRectangle(cornerRadius: 9).fill(Pal.neutral))
    }
}

private struct SideRowStyle: ButtonStyle {
    let selected: Bool
    func makeBody(configuration: Configuration) -> some View { RowBody(configuration: configuration, selected: selected) }

    private struct RowBody: View {
        let configuration: ButtonStyleConfiguration
        let selected: Bool
        @State private var hovering = false
        var body: some View {
            configuration.label
                .background(RoundedRectangle(cornerRadius: 8)
                    .fill(selected ? Pal.active : configuration.isPressed ? Pal.press : hovering ? Pal.hover : .clear))
                .onHover { hovering = $0 }
        }
    }
}

enum LibraryTags {
    @MainActor static func counts(model: AppModel) -> [(name: String, count: Int)] {
        counts(notes: model.notes, tags: model.noteTags)
    }

    static func counts(notes: [LocalNote], tags noteTags: [String: [String]]) -> [(name: String, count: Int)] {
        var spellings: [String] = [], counts: [String: Int] = [:]
        for note in notes {
            for tag in noteTags[note.id] ?? [] {
                let key = NoteTags.key(tag)
                if counts[key] == nil { spellings.append(tag) }
                counts[key, default: 0] += 1
            }
        }
        return NoteTags.distinct(spellings).map { ($0, counts[NoteTags.key($0)] ?? 0) }
    }

    @MainActor static func notes(with tag: String, model: AppModel, trash: Bool = true) -> [LocalNote] {
        let key = NoteTags.key(tag)
        return (model.notes + (trash ? model.trashed : [])).filter { (model.noteTags[$0.id] ?? []).contains { NoteTags.key($0) == key } }
    }
}

struct DriveBox: View {
    @Environment(AppModel.self) private var model
    @Environment(Overlays.self) private var overlays

    var body: some View {
        HStack(spacing: 0) {
            Button(action: press) {
                HStack(spacing: 8) {
                    Icon(name: "ic_cloud", size: 20, tint: cloud)
                    VStack(alignment: .leading, spacing: 0) {
                        Text(verbatim: "Google Drive").font(.system(size: 13, weight: .medium)).foregroundStyle(Pal.ink).lineLimit(1)
                        TimelineView(.periodic(from: .now, by: 30)) { context in
                            Text(line(now: context.date)).font(.system(size: 12))
                                .foregroundStyle(connected || model.link == .connecting ? Pal.muted : Pal.brim).lineLimit(1).truncationMode(.tail)
                        }
                    }
                    Spacer(minLength: 0)
                }
                .padding(.leading, 11)
                .frame(maxWidth: .infinity, minHeight: 46)
                .contentShape(Rectangle())
            }
            .buttonStyle(PressStyle(radius: 8))
            .help(detail)
            .accessibilityLabel("Google Drive, " + line(now: Date()))
            if connected {
                Group {
                    if model.syncing {
                        ProgressView().controlSize(.small).frame(width: 30, height: 30)
                    } else {
                        IconButton(icon: "ic_refresh_cw", help: uiText("지금 동기화 (⌘R)"), box: 30, size: 20) { Task { await model.refresh() } }
                    }
                }
                .padding(.trailing, 6)
            } else if model.link == .connecting {
                IconButton(icon: "ic_x", help: uiText("취소"), box: 30, size: 20) { model.cancelSignIn() }
                    .padding(.trailing, 6)
            }
        }
        .frame(height: 48)
        .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Pal.border, lineWidth: 1))
    }

    private var connected: Bool { if case .connected = model.link { true } else { false } }

    private func press() {
        if connected { overlays.openSettings(.sync) } else { DriveConnect.start(model: model) }
    }

    private var cloud: Color {
        guard connected else { return model.link == .connecting ? Pal.muted : Pal.quiet }
        if model.message != nil { return Pal.danger }
        return model.syncing || model.syncWaitReason != nil ? Pal.muted : Pal.ok
    }

    private func line(now: Date) -> String {
        switch model.link {
        case .connecting: return uiText("브라우저에서 로그인 중")
        case .signedOut, .needsClient: return uiText("연결하기")
        case .connected: break
        }
        if let progress = model.progress { return uiText("%1$@/%2$@ 받는 중", "\(progress.done)", "\(progress.total)") }
        if model.syncing { return uiText("확인하는 중") }
        if let message = model.message { return message }
        if let wait = model.syncWaitReason { return wait }
        guard let last = model.lastSync else { return uiText("library.no_sync_yet") }
        if now.timeIntervalSince(last) < 60 { return uiText("방금 확인") }
        let format = RelativeTime.formatter(locale: InterfaceLanguage.shared.locale, style: .short)
        return uiText("%@ 확인", format.localizedString(for: last, relativeTo: now))
    }

    private var detail: String {
        guard connected else { return uiText("태블릿에서 연결한 것과 같은 Google 계정으로 로그인하면 노트를 주고받아요.") }
        if let message = model.message { return message }
        if case .connected(let account) = model.link, !account.isEmpty { return account }
        return uiText("백업 및 동기화")
    }
}
