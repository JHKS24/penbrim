import AppKit
import PenLensSync
import SwiftUI

enum Shelf {
    static let all = "보관함"
    static let recent = "최근 문서"
    static let favorites = "즐겨찾기"
    static let trash = "휴지통"
    static let folders = "/"
    static let reserved: Set<String> = [all, recent, favorites, trash, folders]
    static let reservedNames = reserved

    static func inFolders(_ shelf: String) -> Bool { shelf == folders || !reserved.contains(shelf) }

    static func here(_ shelf: String) -> String { reserved.contains(shelf) ? "" : shelf }

    static func up(_ shelf: String) -> String {
        if reserved.contains(shelf) { return all }
        return shelf.contains("/") ? FolderPath.parent(shelf) : folders
    }
}

enum LibraryLayout: String, CaseIterable {
    case large = "LARGE", small = "SMALL", list = "LIST", simple = "SIMPLE"
    var title: String {
        switch self {
        case .large: uiText("library.view_large")
        case .small: uiText("library.view_small")
        case .list: uiText("library.view_list")
        case .simple: uiText("library.view_simple")
        }
    }
}

enum LibrarySort: String, CaseIterable {
    case recent = "RECENT", oldest = "OLDEST", title = "TITLE", titleDesc = "TITLE_DESC", pages = "PAGES"
    var title: String {
        switch self {
        case .recent: uiText("library.sort_recent")
        case .oldest: uiText("library.sort_oldest")
        case .title: uiText("library.sort_title")
        case .titleDesc: uiText("library.sort_title_desc")
        case .pages: uiText("library.sort_pages")
        }
    }
    var byDate: Bool { self == .recent || self == .oldest }
}

@MainActor @Observable
final class Favorites {
    private(set) var ids: Set<String>
    init() { ids = Set((UserDefaults.standard.string(forKey: "favorites") ?? "").split(separator: "\n").map(String.init)) }
    func contains(_ id: String) -> Bool { ids.contains(id) }
    func toggle(_ id: String) {
        if ids.contains(id) { ids.remove(id) } else { ids.insert(id) }
        UserDefaults.standard.set(ids.sorted().joined(separator: "\n"), forKey: "favorites")
    }
}

@MainActor @Observable
final class LibrarySelection {
    var on = false
    var ids: Set<String> = []
    private(set) var anchor: String?

    func start(_ id: String? = nil) {
        on = true
        ids = id.map { [$0] } ?? []
        anchor = id
    }

    func toggle(_ id: String) {
        if ids.contains(id) { ids.remove(id) } else { ids.insert(id) }
        anchor = id
    }

    func extend(to id: String, order: [String]) {
        guard let end = order.firstIndex(of: id) else { return }
        let start = anchor.flatMap { order.firstIndex(of: $0) } ?? end
        on = true
        ids.formUnion(order[min(start, end)...max(start, end)])
        if anchor == nil { anchor = id }
    }

    func set(_ picked: Set<String>) {
        on = true
        ids = picked
    }

    func end() {
        on = false
        ids = []
        anchor = nil
    }
}

struct NoteFrames: PreferenceKey {
    static let defaultValue: [String: CGRect] = [:]
    static func reduce(value: inout [String: CGRect], nextValue: () -> [String: CGRect]) {
        value.merge(nextValue()) { $1 }
    }
}

extension View {
    func noteFrame(_ id: String) -> some View {
        background(GeometryReader { g in
            Color.clear.preference(key: NoteFrames.self, value: [id: g.frame(in: .named("notes"))])
        })
    }
}

extension EnvironmentValues {
    @Entry var libraryFlows: LibraryFlows? = nil
}

extension LocalNote {
    var changed: Date {
        let came = uploaded ?? received
        guard let mine = editedHere else { return came }
        return max(came, mine)
    }

    var drawnStamp: String { sha + (editedHere.map { ":\($0.timeIntervalSince1970)" } ?? "") }
}

enum LibraryQuery {
    static func normalized(_ s: String) -> String { s.precomposedStringWithCanonicalMapping.lowercased() }

    static func apply(_ notes: [LocalNote], shelf: String, query: String, favorites: Set<String>, pinTop: Bool,
                      sort: LibrarySort) -> (notes: [LocalNote], pinned: Set<String>) {
        let terms = normalized(query).split(whereSeparator: \.isWhitespace).map(String.init)
        let here = Shelf.here(shelf)
        let inFolders = Shelf.inFolders(shelf)
        let searching = !terms.isEmpty
        let pinned: Set<String> = pinTop && shelf != Shelf.favorites ? favorites : []
        let locale = InterfaceLanguage.shared.locale
        func titleOrder(_ a: LocalNote, _ b: LocalNote) -> ComparisonResult {
            normalized(a.name).compare(normalized(b.name), options: [.caseInsensitive, .numeric, .widthInsensitive], locale: locale)
        }
        let picked = notes.filter { note in
            (!inFolders || (searching ? FolderPath.within(note.folder, here) : note.folder == here)) && (shelf != Shelf.favorites || favorites.contains(note.id)) && {
                if !searching { return true }
                let hay = normalized([note.name, note.folder, note.kind == .pdf ? "PDF" : uiText("common.note")].joined(separator: " "))
                return terms.allSatisfy(hay.contains)
            }()
        }
        let sorted = picked.sorted { a, b in
            let pa = pinned.contains(a.id), pb = pinned.contains(b.id)
            if pa != pb { return pa }
            let order: ComparisonResult = switch sort {
            case .recent: a.changed == b.changed ? titleOrder(a, b) : (a.changed > b.changed ? .orderedAscending : .orderedDescending)
            case .oldest: a.changed == b.changed ? titleOrder(a, b) : (a.changed < b.changed ? .orderedAscending : .orderedDescending)
            case .title: titleOrder(a, b)
            case .titleDesc: titleOrder(b, a)
            case .pages: a.pages == b.pages ? titleOrder(a, b) : (a.pages > b.pages ? .orderedAscending : .orderedDescending)
            }
            return order == .orderedSame ? a.id < b.id : order == .orderedAscending
        }
        return (shelf == Shelf.recent ? Array(sorted.prefix(40)) : sorted, pinned)
    }

    static func sections(_ notes: [LocalNote], pinned: Set<String>, byDate: Bool, now: Date = Date()) -> [(title: String?, notes: [LocalNote])] {
        let calendar = Calendar.current
        let today = calendar.startOfDay(for: now)
        let year = calendar.component(.year, from: now)
        func label(_ note: LocalNote) -> String? {
            if pinned.contains(note.id) { return uiText("library.favorites") }
            guard byDate else { return nil }
            let date = note.changed
            if date >= today { return uiText("library.sec_today") }
            if date >= today.addingTimeInterval(-6 * 86_400) { return uiText("library.sec_week") }
            if date >= today.addingTimeInterval(-29 * 86_400) { return uiText("library.sec_month") }
            let locale = InterfaceLanguage.shared.locale
            if calendar.component(.year, from: date) == year { return date.formatted(.dateTime.month(.wide).locale(locale)) }
            return date.formatted(.dateTime.year().month(.wide).locale(locale))
        }
        var out: [(String?, [LocalNote])] = []
        for note in notes {
            let title = label(note)
            if let last = out.last, last.0 == title { out[out.count - 1].1.append(note) } else { out.append((title, [note])) }
        }
        return out
    }

    static func timeLabel(_ date: Date, now: Date = Date()) -> String {
        let calendar = Calendar.current
        let locale = InterfaceLanguage.shared.locale
        if calendar.component(.year, from: date) != calendar.component(.year, from: now) {
            return date.formatted(.dateTime.year().month().day().locale(locale))
        }
        if calendar.isDate(date, inSameDayAs: now) { return date.formatted(.dateTime.hour().minute().locale(locale)) }
        return date.formatted(.dateTime.month().day().locale(locale))
    }

}

struct LibraryScreen: View {
    @Environment(AIModel.self) private var ai
    @Environment(AppModel.self) private var model
    @Environment(Overlays.self) private var overlays
    @Environment(\.backRouter) private var backRouter
    @Environment(Favorites.self) private var favorites
    @Environment(\.titleInset) private var titleInset
    @Binding var shelf: String
    let open: (LocalNote) -> Void

    @AppStorage("view") private var layoutRaw = LibraryLayout.large.rawValue
    @AppStorage("sort") private var sortRaw = LibrarySort.recent.rawValue
    @AppStorage("group-by-date") private var grouped = true
    @AppStorage("favorites-top") private var favoritesTop = false
    @AppStorage("library-rail") private var railShown = true
    @State private var searching = false
    @State private var query = ""
    @State private var scrolled = false
    @State private var selection = LibrarySelection()
    @FocusState private var searchFocused: Bool
    @State private var frames: [String: CGRect] = [:]
    @State private var box: CGRect?
    @State private var boxBase: Set<String>?
    @State private var dropping = false

    private var flows: LibraryFlows { LibraryFlows(model: model, overlays: overlays, shelf: $shelf, open: open) }
    private var trash: Bool { shelf == Shelf.trash }

    private var layout: LibraryLayout { LibraryLayout(rawValue: layoutRaw) ?? .large }
    private var sort: LibrarySort { LibrarySort(rawValue: sortRaw) ?? .recent }

    var body: some View {
        HStack(spacing: 0) {
            if railShown {
                Rail(shelf: $shelf, onPick: { searching = false; query = ""; selection.end() }, hide: { toggleRail() })
                    .frame(width: 240)
                    .transition(.move(edge: .leading))
                Rectangle().fill(Pal.border).frame(width: 1)
            }
            main
        }
        .background(Pal.bg)
        .environment(\.libraryFlows, flows)
        .environment(selection)
        .onChange(of: shelf) { selection.end() }
        .onChange(of: selection.on) { _, on in overlays.noticeLift = on ? 92 : 0 }
        .onDisappear { overlays.noticeLift = 0 }
        .onAppear { backRouter?.set("library") { stepBack() } }
        .onDisappear { backRouter?.remove("library") }
        .background {
            Group {
                Button("") { stepBack() }.keyboardShortcut("[")
                Button("") { toggleRail() }.keyboardShortcut("s", modifiers: [.control, .command])
            }
            .opacity(0).allowsHitTesting(false)
        }
    }

    @Environment(\.accessibilityReduceMotion) private var still
    private func toggleRail() { withAnimation(still ? nil : Motion.settle) { railShown.toggle() } }

    @discardableResult
    private func stepBack() -> Bool {
        if selection.on { selection.end(); return true }
        if searching { closeSearch(); return true }
        guard shelf != Shelf.all else { return false }
        shelf = Shelf.up(shelf)
        return true
    }

    private var visible: (notes: [LocalNote], pinned: Set<String>) {
        if trash { return LibraryQuery.apply(model.trashed, shelf: shelf, query: query, favorites: [], pinTop: false, sort: .recent) }
        return LibraryQuery.apply(model.notes, shelf: shelf, query: query, favorites: favorites.ids, pinTop: favoritesTop, sort: sort)
    }

    private func press(_ note: LocalNote) {
        let keys = Self.keys
        if keys.contains(.shift) { selection.extend(to: note.id, order: visible.notes.map(\.id)); return }
        if keys.contains(.command) {
            if selection.on { selection.toggle(note.id) } else { selection.start(note.id) }
            return
        }
        if selection.on { selection.toggle(note.id); return }
        if trash { selection.start(note.id); return }
        open(note)
    }

    private static var keys: NSEvent.ModifierFlags {
        (NSApp.currentEvent.map { $0.modifierFlags } ?? NSEvent.modifierFlags).intersection(.deviceIndependentFlagsMask)
    }

    private func dragBox(_ drag: DragGesture.Value) {
        if boxBase == nil {
            let keys = Self.keys
            boxBase = (keys.contains(.shift) || keys.contains(.command)) && selection.on ? selection.ids : []
        }
        let rect = CGRect(x: min(drag.startLocation.x, drag.location.x), y: min(drag.startLocation.y, drag.location.y),
                          width: abs(drag.location.x - drag.startLocation.x), height: abs(drag.location.y - drag.startLocation.y))
        box = rect
        let shown = Set(visible.notes.map(\.id))
        let hits = Set(frames.filter { shown.contains($0.key) && $0.value.intersects(rect) }.keys)
        let picked = (boxBase ?? []).union(hits)
        if !picked.isEmpty { selection.set(picked) } else if selection.on { selection.set([]) }
    }

    private func endBox() {
        box = nil; boxBase = nil
        if selection.on && selection.ids.isEmpty { selection.end() }
    }

    private var title: String {
        switch shelf {
        case Shelf.all: uiText("library.all")
        case Shelf.folders: uiText("library.folder_heading")
        case Shelf.recent: uiText("library.recent")
        case Shelf.favorites: uiText("library.favorites")
        case Shelf.trash: uiText("library.trash")
        default: FolderPath.name(shelf)
        }
    }

    private var tiles: [String] {
        guard Shelf.inFolders(shelf), query.trimmingCharacters(in: .whitespaces).isEmpty else { return [] }
        return FolderPath.children(Shelf.here(shelf), in: model.folders)
    }

    private func subtitle(_ count: Int) -> String {
        if trash && query.trimmingCharacters(in: .whitespaces).isEmpty { return count == 0 ? uiText("library.trash_empty") : uiText("library.notes", Int64(count)) }
        let counts: String
        if !query.trimmingCharacters(in: .whitespaces).isEmpty { counts = uiText("library.results", Int64(count)) }
        else if !tiles.isEmpty { counts = uiText("library.folders_notes", Int64(tiles.count), Int64(count)) }
        else { counts = uiText("library.notes", Int64(count)) }
        let parent = Shelf.reserved.contains(shelf) ? "" : FolderPath.parent(shelf)
        return parent.isEmpty ? counts : uiText("library.2_in_1", "\(FolderPath.label(parent))", "\(counts)")
    }

    private var main: some View {
        let shown = visible
        return VStack(spacing: 0) {
            bar.frame(height: 60).padding(.leading, 20).padding(.trailing, 14).padding(.top, titleInset)
            Rectangle().fill(Pal.border).frame(height: 1)
                .opacity(scrolled || searching ? 1 : 0)
                .animation(Motion.easeOut, value: scrolled || searching)
            GeometryReader { geometry in
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 0) {
                        titleRow(count: shown.notes.count)
                        content(shown, width: geometry.size.width - 56)
                    }
                    .frame(maxWidth: .infinity, alignment: .topLeading)
                    .padding(.horizontal, 28)
                    .padding(.bottom, 132)
                    .frame(maxWidth: .infinity, minHeight: geometry.size.height, alignment: .topLeading)
                    .coordinateSpace(name: "notes")
                    .onPreferenceChange(NoteFrames.self) { frames = $0 }
                    .background(Color.clear.contentShape(Rectangle()).gesture(
                        DragGesture(minimumDistance: 4, coordinateSpace: .named("notes"))
                            .onChanged { dragBox($0) }
                            .onEnded { _ in endBox() }))
                    .overlay(alignment: .topLeading) {
                        if let box {
                            RoundedRectangle(cornerRadius: 4).fill(Pal.accent.opacity(0.08))
                                .overlay(RoundedRectangle(cornerRadius: 4).strokeBorder(Pal.accent.opacity(0.7), lineWidth: 1))
                                .frame(width: box.width, height: box.height)
                                .offset(x: box.minX, y: box.minY)
                                .allowsHitTesting(false)
                        }
                    }
                }
                .coordinateSpace(name: "library")
                .scrollIndicators(.automatic)
                .dropDestination(for: URL.self) { urls, _ in
                    let files = urls.filter(\.isFileURL)
                    guard !trash, !files.isEmpty else { return false }
                    flows.importFiles(files)
                    return true
                } isTargeted: { dropping = $0 && !trash }
                .overlay {
                    if dropping {
                        RoundedRectangle(cornerRadius: 12).strokeBorder(Pal.accent, lineWidth: 2)
                            .background(RoundedRectangle(cornerRadius: 12).fill(Pal.accent.opacity(0.05)))
                            .padding(8)
                            .allowsHitTesting(false)
                    }
                }
            }
        }
        .overlay(alignment: .bottom) {
            if selection.on {
                SelectionBar(notes: shown.notes, trash: trash)
                    .padding(.bottom, 24)
                    .transition(.move(edge: .bottom).combined(with: .opacity))
            }
        }
        .overlay(alignment: .bottomTrailing) {
            if !trash && !selection.on {
                Button { flows.newNote() } label: {
                    Icon(name: "ic_plus", size: 28, tint: .white)
                        .frame(width: 64, height: 64)
                        .background(Circle().fill(Pal.accent))
                        .shadow(color: .black.opacity(0.2), radius: 6, y: 3)
                        .contentShape(Circle())
                }
                .buttonStyle(PressStyle(radius: 32))
                .keyboardShortcut("n")
                .help(uiText("library.new_note_n") + "\n" + uiText("오른쪽 클릭이나 ⇧⌘N으로 용지와 넘기는 방향을 골라 만들어요."))
                .accessibilityLabel(uiText("library.new_note"))
                .accessibilityAction(named: uiText("새 노트 스타일")) { flows.newNoteStyled() }
                .contextMenu {
                    Button(uiText("library.new_note")) { flows.newNote() }
                    Button(uiText("새 노트 스타일")) { flows.newNoteStyled() }
                }
                .background {
                    Button("") { flows.newNoteStyled() }.keyboardShortcut("n", modifiers: [.command, .shift]).hidden()
                }
                .padding(.trailing, 28).padding(.bottom, 28)
            }
        }
        .animation(.easeOut(duration: 0.18), value: selection.on)
    }

    @ViewBuilder private var bar: some View {
        if searching {
            HStack(spacing: 4) {
                IconButton(icon: "ic_arrow_left", help: uiText("library.close_search"), box: 48) { closeSearch() }
                TextField("", text: $query, prompt: Text(uiText("library.search_ph")).foregroundStyle(Pal.quiet))
                    .textFieldStyle(.plain)
                    .font(.pen(16))
                    .foregroundStyle(Pal.ink)
                    .focused($searchFocused)
                    .padding(.horizontal, 16)
                    .frame(height: 44)
                    .background(RoundedRectangle(cornerRadius: 22).fill(Pal.neutral))
                    .padding(.trailing, 10)
                    .onExitCommand { closeSearch() }
            }
            .onAppear { searchFocused = true }
        } else {
            HStack(spacing: 0) {
                if !railShown {
                    IconButton(icon: "ic_panel_left", help: uiText("library.show_sidebar_s"), box: 48) { toggleRail() }
                        .padding(.leading, -12).padding(.trailing, 4)
                }
                if !Shelf.reserved.contains(shelf) {
                    let up = Shelf.up(shelf)
                    IconButton(icon: "ic_arrow_left", help: up == Shelf.folders ? uiText("library.back_to_folders_esc") : uiText("library.back_to_esc", "\(FolderPath.name(up))"), box: 48) {
                        shelf = up
                    }
                    .padding(.leading, -12)
                }
                Text(title).font(.pen(19, true)).foregroundStyle(Pal.ink).lineLimit(1)
                    .opacity(scrolled ? 1 : 0)
                    .animation(Motion.easeOut, value: scrolled)
                    .padding(.leading, 8)
                Spacer(minLength: 8)
                if trash {
                    if !model.trashed.isEmpty { PenButton(label: uiText("library.empty"), size: 15, height: 44) { flows.emptyTrash() } }
                } else {
                    PenButton(label: uiText("library.import_pdf"), icon: "ic_file_input", size: 15, height: 44) { flows.importPDFs() }.padding(.trailing, 2)
                }
                if !trash { MenuButton(icon: "ic_sort", help: uiText("library.sort"), box: 48) { frame in sortMenu(frame) } }
                MenuButton(icon: "ic_layout_grid", help: uiText("library.view"), box: 48) { frame in layoutMenu(frame) }
                IconButton(icon: "ic_search", help: uiText("search.ph"), box: 48) { searching = true }
                MenuButton(icon: "ic_ellipsis_vertical", help: uiText("library.sel_more"), box: 48) { frame in moreMenu(frame) }
            }
        }
    }

    private func closeSearch() {
        searching = false
        query = ""
    }

    private func moreMenu(_ frame: CGRect) -> MenuSpec {
        let here = Shelf.inFolders(shelf) ? Shelf.here(shelf) : ""
        var groups: [[MenuEntry]] = [
            [MenuEntry(label: uiText("pm.select"), icon: "ic_square_check", enabled: !visible.notes.isEmpty) { selection.start() },
             MenuEntry(label: uiText("library.view"), icon: "ic_layout_grid", more: true) { overlays.show(layoutMenu(frame)) },
             MenuEntry(label: uiText("library.sort"), icon: "ic_sort", enabled: !trash, more: true) { overlays.show(sortMenu(frame)) }],
        ]
        if trash {
            groups.append([MenuEntry(label: uiText("library.empty_trash.library"), icon: "ic_trash_2", enabled: !model.trashed.isEmpty, danger: true) { flows.emptyTrash() }])
        } else {
            groups.append([MenuEntry(label: uiText("library.ai_chats"), icon: "ic_history") {
                ConversationSheet.show(space: nil, ai: ai, overlays: overlays, openNote: open)
            }])
            groups.append([MenuEntry(label: here.isEmpty ? uiText("library.add_folder") : uiText("library.add_a_folder_here"), icon: "ic_folder_plus") { flows.addFolder(in: here) },
                           MenuEntry(label: uiText("library.manage_folders"), icon: "ic_folder", enabled: !model.folderTree.isEmpty) { manageFolders() }])
        }
        groups.append([MenuEntry(label: uiText("library.refresh"), icon: "ic_refresh_cw", enabled: !model.syncing) { Task { await model.refresh() } }])
        return MenuSpec(anchor: frame, groups: groups, width: 268)
    }

    private func manageFolders() {
        let folders = model.folderTree
        let flows = self.flows, overlays = self.overlays
        overlays.show(DialogSpec(title: uiText("library.manage_folders"), content: AnyView(ItemRows(items: folders.map(FolderPath.label)) { index in
            let name = folders[index]
            overlays.show(DialogSpec(title: FolderPath.label(name), content: AnyView(ItemRows(items: [uiText("library.add_a_folder_here"), uiText("c.rename"), uiText("library.delete_folder.library")]) { pick in
                overlays.dialog = nil
                switch pick {
                case 0: flows.addFolder(in: name)
                case 1: flows.renameFolder(name)
                default: flows.removeFolder(name)
                }
            }), buttons: [DialogButton(label: uiText("range.close")) {}]))
        }), buttons: [DialogButton(label: uiText("range.close")) {}]))
    }

    private func layoutMenu(_ frame: CGRect) -> MenuSpec {
        MenuSpec(anchor: frame, groups: [LibraryLayout.allCases.map { option in
            MenuEntry(label: option.title, chosen: option == layout) { layoutRaw = option.rawValue }
        }], width: 220)
    }

    private func sortMenu(_ frame: CGRect) -> MenuSpec {
        MenuSpec(anchor: frame, groups: [
            LibrarySort.allCases.map { option in MenuEntry(label: option.title, chosen: option == sort) { sortRaw = option.rawValue } },
            [MenuEntry(label: uiText("library.group_by_date"), enabled: sort.byDate, checked: grouped) { grouped.toggle() },
             MenuEntry(label: uiText("library.fav_top"), checked: favoritesTop) { favoritesTop.toggle() }],
        ], width: 268)
    }

    private func titleRow(count: Int) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(title).font(.pen(30, true)).foregroundStyle(Pal.ink).lineLimit(1)
            Text(subtitle(count)).font(.pen(14)).foregroundStyle(Pal.muted)
        }
        .padding(.horizontal, 2)
        .padding(.top, 2)
        .padding(.bottom, 8)
        .frame(height: 92, alignment: .leading)
        .background(GeometryReader { g in
            Color.clear
                .onChange(of: g.frame(in: .named("library")).maxY) { _, maxY in
                    let next = maxY < 46
                    if next != scrolled { scrolled = next }
                }
        })
    }

    @ViewBuilder
    private func content(_ shown: (notes: [LocalNote], pinned: Set<String>), width: CGFloat) -> some View {
        let folders = tiles
        let showFolders = !folders.isEmpty
        if showFolders { FolderTiles(folders: folders, counts: folderCounts, width: width) { shelf = $0 } }
        if shown.notes.isEmpty && !showFolders {
            Text(emptyText)
                .font(.pen(15)).foregroundStyle(Pal.muted).multilineTextAlignment(.center)
                .frame(maxWidth: .infinity)
                .padding(.top, 56).padding(.bottom, 24).padding(.horizontal, 12)
        } else {
            let sections = LibraryQuery.sections(shown.notes, pinned: shown.pinned, byDate: grouped && sort.byDate)
            let keyed = sections.enumerated().map { (key: "section:" + $0.element.notes[0].id, index: $0.offset, section: $0.element) }
            ForEach(keyed, id: \.key) { item in
                let index = item.index, section = item.section
                if let heading = section.title ?? (index == 0 && showFolders ? uiText("common.note") : nil) {
                    Text(heading).font(.pen(17, true)).foregroundStyle(Pal.ink)
                        .padding(.horizontal, 2).padding(.top, 22).padding(.bottom, 12)
                }
                switch layout {
                case .large, .small: NoteGrid(notes: section.notes, small: layout == .small, width: width, trash: trash, open: press)
                case .list, .simple:
                    ForEach(section.notes, id: \.id) { note in
                        NoteItemRow(note: note, simple: layout == .simple, trash: trash,
                                    showFolder: !Shelf.inFolders(shelf) || !query.trimmingCharacters(in: .whitespaces).isEmpty) { press(note) }
                    }
                }
            }
        }
    }

    private var emptyText: String {
        if !query.isEmpty { return uiText("library.empty_search") }
        if trash { return uiText("library.trash_is_empty") }
        if shelf == Shelf.favorites { return uiText("library.no_favorite_notes_nright_click_a_note_and_choose") }
        if !Shelf.reserved.contains(shelf) { return uiText("library.no_notes_in_this_folder_nuse_the_button_at") }
        return uiText("library.no_notes_yet_nuse_the_button_at_the_bottom")
    }

    private var folderCounts: [String: Int] { FolderPath.counts(model.notes.map(\.folder)) }
}

struct Rail: View {
    @Environment(AppModel.self) private var model
    @Environment(Favorites.self) private var favorites
    @Environment(\.libraryFlows) private var flows
    @Environment(\.openSettings) private var openSettings
    @Environment(\.titleInset) private var titleInset
    @Binding var shelf: String
    let onPick: () -> Void
    let hide: () -> Void
    @State private var open = Set(UserDefaults.standard.stringArray(forKey: "library-folders-open") ?? [])
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 0) {
                Icon(name: "penlens", size: 32, tint: nil).padding(.leading, 6)
                Text(verbatim: "Penbrim").font(.pen(19, true)).foregroundStyle(Pal.ink).lineLimit(1).padding(.leading, 10)
                Spacer(minLength: 0)
                IconButton(icon: "ic_panel_left", help: uiText("library.hide_sidebar_s")) { hide() }
                IconButton(icon: "ic_settings", help: uiText("set.title")) { openSettings() }
            }
            .frame(height: 48)
            .padding(.bottom, 12)
            ScrollView {
                VStack(spacing: 2) {
                    entry(Shelf.all, icon: "ic_library_big", title: uiText("library.all"), count: model.notes.count)
                    entry(Shelf.folders, icon: "ic_folder", title: uiText("library.folder_heading"), count: nil).dropNotes(into: "")
                    entry(Shelf.recent, icon: "ic_history", title: uiText("library.recent"), count: nil)
                    entry(Shelf.favorites, icon: "ic_star", title: uiText("library.favorites"), count: model.notes.filter { favorites.contains($0.id) }.count)
                    entry(Shelf.trash, icon: "ic_trash_2", title: uiText("library.trash"), count: model.trashed.count)
                    Rectangle().fill(Pal.border).frame(height: 1).padding(.horizontal, 6).padding(.vertical, 10)
                    HStack(spacing: 0) {
                        Text(uiText("library.folder_heading")).font(.pen(13, true)).foregroundStyle(Pal.muted).padding(.leading, 12)
                        Spacer()
                        IconButton(icon: "ic_folder_plus", help: uiText("library.add_folder"), box: 40, size: 20) { flows?.addFolder(in: "") }
                    }
                    .frame(height: 40)
                    let counts = FolderPath.counts(model.notes.map(\.folder))
                    let tree = model.folderTree
                    let parents = Set(tree.map(FolderPath.parent).filter { !$0.isEmpty })
                    ForEach(tree.filter(shown), id: \.self) { folder in
                        entry(folder, icon: "ic_folder", title: FolderPath.name(folder), count: counts[folder] ?? 0,
                              tint: Color(argb: Pal.folders[0]), indent: min(FolderPath.depth(folder), 4),
                              cloud: model.driveMarks.folders.contains(folder),
                              fold: parents.isEmpty ? nil : .some(parents.contains(folder) ? open.contains(folder) : nil))
                            .contextMenu { FolderMenu(path: folder) }
                            .dropNotes(into: folder)
                    }
                    if model.folderTree.isEmpty {
                        Text(uiText("library.add_folders_to_organize_your_notes")).font(.pen(12)).foregroundStyle(Pal.muted)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(.leading, 12).padding(.top, 2).padding(.bottom, 6)
                    }
                }
            }
            .scrollIndicators(.automatic)
            SyncButton().padding(.top, 8)
        }
        .padding(.horizontal, 12)
        .padding(.top, 16 + titleInset)
        .padding(.bottom, 12)
        .background(Pal.rail)
        .onAppear { reveal(shelf) }
        .onChange(of: shelf) { _, now in reveal(now) }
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
        guard !Shelf.reserved.contains(folder) else { return }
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

    private func entry(_ label: String, icon: String, title: String, count: Int?, tint: Color? = nil, indent: Int = 0,
                       cloud: Bool = false, fold: Bool?? = nil) -> some View {
        let active = shelf == label
        let lead: CGFloat = (fold == nil ? 14 : 26) + 16 * CGFloat(indent)
        return Button {
            shelf = label
            onPick()
        } label: {
            HStack(spacing: 0) {
                Icon(name: icon, size: 20, tint: tint ?? (active ? Pal.accent : Pal.muted)).padding(.trailing, 12)
                Text(title).font(.pen(14, active)).foregroundStyle(active ? Pal.ink : Pal.muted).lineLimit(1)
                Spacer(minLength: 8)
                if cloud { Icon(name: "ic_cloud", size: 16, tint: Pal.quiet).padding(.trailing, 6) }
                if let count { Text("\(count)").font(.pen(13)).foregroundStyle(Pal.quiet) }
            }
            .padding(.leading, lead).padding(.trailing, 12)
            .frame(height: 36)
            .contentShape(Rectangle())
        }
        .buttonStyle(RowStyle(radius: 6, selected: active, marked: true))
        .accessibilityLabel(title + (count.map { ", \($0)" } ?? "") + (cloud ? ", " + uiText("drive.mark") : ""))
        .accessibilityAddTraits(active ? .isSelected : [])
        .overlay(alignment: .leading) {
            if case .some(.some(let isOpen)) = fold {
                Button { toggle(label) } label: {
                    Icon(name: "ic_chevron_right", size: 14, tint: Pal.quiet)
                        .rotationEffect(.degrees(isOpen ? 90 : 0))
                        .frame(width: 22, height: 36)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .padding(.leading, lead - 24)
                .help(isOpen ? uiText("접기 (Option: 안쪽 폴더까지)") : uiText("펼치기 (Option: 안쪽 폴더까지)"))
                .accessibilityLabel(uiText(isOpen ? "%@ 접기" : "%@ 펼치기", title))
            }
        }
    }
}

struct SyncButton: View {
    @Environment(AppModel.self) private var model
    @Environment(\.openSettings) private var openSettings

    var body: some View {
        Button {
            if case .connected = model.link { Task { await model.refresh() } } else { openSettings() }
        } label: {
            HStack(spacing: 6) {
                if model.syncing {
                    ProgressView().controlSize(.small).frame(width: 19, height: 19)
                } else {
                    Icon(name: "ic_refresh_cw", size: 19, tint: Pal.muted)
                }
                Text(label).font(.pen(13, true)).foregroundStyle(Pal.muted).lineLimit(1).truncationMode(.middle)
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 10)
            .frame(height: 42)
            .background(RoundedRectangle(cornerRadius: 10).fill(Pal.paper))
            .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(Pal.border, lineWidth: 1))
            .contentShape(Rectangle())
        }
        .buttonStyle(PressStyle(radius: 10))
        .help(detail)
    }

    private var label: String {
        if let progress = model.progress { return uiText("library.receiving", "\(progress.done)", "\(progress.total)") }
        if model.syncing { return uiText("library.checking_backup") }
        switch model.link {
        case .connected(let account): return account.isEmpty ? "Google Drive" : account
        case .connecting: return uiText("library.connecting")
        case .signedOut, .needsClient: return uiText("sync.connect")
        }
    }

    private var detail: String {
        guard case .connected = model.link else { return uiText("library.connect_to_google_drive_to_sync_tablet_notes") }
        guard let last = model.lastSync else { return uiText("library.no_sync_yet") }
        if last.timeIntervalSinceNow > -60 { return uiText("library.just_synced_click_to_sync_again") }
        let format = RelativeDateTimeFormatter()
        format.locale = InterfaceLanguage.shared.locale
        return uiText("library.downloaded_at", format.localizedString(for: last, relativeTo: Date()))
    }
}

struct NoteGrid: View {
    let notes: [LocalNote]
    let small: Bool
    let width: CGFloat
    var trash = false
    let open: (LocalNote) -> Void

    var body: some View {
        let gap: CGFloat = small ? 12 : 16
        let minimum: CGFloat = small ? 128 : 180
        let columns = max(2, Int((width + gap) / (minimum + gap)))
        let cell = floor((width - gap * CGFloat(columns - 1)) / CGFloat(columns))
        let rows = stride(from: 0, to: notes.count, by: columns).map { Array(notes[$0..<min($0 + columns, notes.count)]) }
        ForEach(rows.map { (key: "row:" + $0[0].id, notes: $0) }, id: \.key) { item in
            let row = item.notes
            HStack(alignment: .top, spacing: gap) {
                ForEach(row, id: \.id) { note in NoteCell(note: note, cell: cell, small: small, trash: trash) { open(note) } }
                Spacer(minLength: 0)
            }
            .padding(.bottom, 20)
        }
    }
}

struct NoteCell: View {
    let note: LocalNote
    let cell: CGFloat
    let small: Bool
    var trash = false
    let open: () -> Void
    @Environment(Favorites.self) private var favorites
    @Environment(LibrarySelection.self) private var selection
    @State private var thumbnail: NSImage?
    @Environment(\.colorScheme) private var scheme
    @AppStorage(NoteDark.key) private var noteDark = true
    private var dark: Bool { scheme == .dark && noteDark }

    var body: some View {
        Group {
            VStack(spacing: 0) {
                ZStack {
                    RoundedRectangle(cornerRadius: 14).fill(Pal.paper)
                    RoundedRectangle(cornerRadius: 14).strokeBorder(Pal.border, lineWidth: 1)
                    if let thumbnail {
                        Image(nsImage: thumbnail).resizable().interpolation(.high).aspectRatio(contentMode: .fill)
                            .frame(width: cell, height: cell, alignment: .topLeading).clipped()
                    }
                    if favorites.contains(note.id) {
                        Icon(name: "ic_star", size: 18, tint: Color(argb: 0xFFE8_A93A))
                            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing).padding(8)
                    }
                    if note.kind == .pdf {
                        Text("PDF").font(.pen(10, true)).foregroundStyle(.white)
                            .padding(.horizontal, 6).frame(height: 18)
                            .background(RoundedRectangle(cornerRadius: 6).fill(Color(argb: 0xCC20_2431)))
                            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomLeading).padding(8)
                    }
                    if note.driveOnly {
                        Icon(name: "ic_cloud_download", size: 16, tint: .white)
                            .frame(width: 26, height: 18)
                            .background(RoundedRectangle(cornerRadius: 6).fill(Color(argb: 0xCC20_2431)))
                            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing).padding(8)
                    }
                    if selection.on {
                        PickMark(on: selection.ids.contains(note.id))
                            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading).padding(8)
                    }
                }
                .frame(width: cell, height: cell)
                .clipShape(RoundedRectangle(cornerRadius: 14))
                .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(Pal.accent, lineWidth: 2)
                    .opacity(selection.on && selection.ids.contains(note.id) ? 1 : 0))
                Text(note.name)
                    .font(.pen(small ? 13 : 14, true)).foregroundStyle(Pal.ink)
                    .lineLimit(2).multilineTextAlignment(.center).lineSpacing((small ? 13 : 14) * 0.1)
                    .frame(width: cell)
                    .padding(.top, 10)
                Text(LibraryQuery.timeLabel(note.changed)).font(.pen(12)).foregroundStyle(Pal.muted).lineLimit(1)
                    .padding(.top, 4)
            }
            .frame(width: cell)
            .contentShape(Rectangle())
        }
        .modifier(RowPlate(radius: 16))
        .onTapGesture(perform: open)
        .noteFrame(note.id)
        .contextMenu { NoteContextMenu(note: note, trash: trash) }
        .draggedNotes(note, enabled: !trash)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
        .accessibilityAction { open() }
        .accessibilityLabel("\(note.name), \(LibraryQuery.timeLabel(note.changed))\(note.kind == .pdf ? ", PDF" : "")"
                            + (note.driveOnly ? uiText("library.on_drive_only") : ""))
        .task(id: note.id + note.drawnStamp + (small ? "s" : "l") + (note.driveOnly ? "d" : "") + (dark ? "/dark" : "")) {
            thumbnail = await Thumbnails.shared.image(note, width: small ? 198 : 278, dark: dark)
        }
    }
}

struct NoteItemRow: View {
    let note: LocalNote
    let simple: Bool
    var trash = false
    let showFolder: Bool
    let open: () -> Void
    @Environment(Favorites.self) private var favorites
    @Environment(LibrarySelection.self) private var selection
    @State private var thumbnail: NSImage?
    @Environment(\.colorScheme) private var scheme
    @AppStorage(NoteDark.key) private var noteDark = true
    private var dark: Bool { scheme == .dark && noteDark }

    var body: some View {
        Group {
            HStack(spacing: 0) {
                if selection.on { PickMark(on: selection.ids.contains(note.id)).padding(.leading, 4).padding(.trailing, 12) }
                if simple {
                    Icon(name: note.kind == .pdf ? "ic_file_text" : "ic_notebook_text", size: 22, tint: Pal.muted).padding(.leading, 4)
                } else {
                    ZStack {
                        Pal.paper
                        if let thumbnail {
                            Image(nsImage: thumbnail).resizable().aspectRatio(contentMode: .fill)
                                .frame(width: 64, height: 64, alignment: .topLeading).clipped()
                        }
                    }
                    .frame(width: 64, height: 64)
                    .clipShape(RoundedRectangle(cornerRadius: 10))
                    .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(Pal.border, lineWidth: 1))
                }
                VStack(alignment: .leading, spacing: 4) {
                    Text(note.name).font(.pen(16, true)).foregroundStyle(Pal.ink).lineLimit(1)
                    Text(detail).font(.pen(13)).foregroundStyle(Pal.muted).lineLimit(1)
                }
                .padding(.leading, 16)
                Spacer(minLength: 0)
                if note.driveOnly { Icon(name: "ic_cloud_download", size: 20, tint: Pal.muted).padding(.leading, 8) }
                Icon(name: "ic_star", size: 18, tint: Color(argb: 0xFFE8_A93A))
                    .opacity(favorites.contains(note.id) ? 1 : 0)
                    .padding(.horizontal, 8)
            }
            .padding(.horizontal, 8)
            .frame(height: simple ? 60 : 84)
            .contentShape(Rectangle())
        }
        .modifier(RowPlate(radius: 12, selected: selection.on && selection.ids.contains(note.id)))
        .onTapGesture(perform: open)
        .noteFrame(note.id)
        .contextMenu { NoteContextMenu(note: note, trash: trash) }
        .draggedNotes(note, enabled: !trash)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
        .accessibilityAction { open() }
        .accessibilityLabel("\(note.name), \(detail)" + (note.driveOnly ? uiText("library.on_drive_only") : ""))
        .task(id: note.id + note.drawnStamp + (simple ? "s" : "l") + (note.driveOnly ? "d" : "") + (dark ? "/dark" : "")) {
            if !simple { thumbnail = await Thumbnails.shared.image(note, width: 64, dark: dark) }
        }
    }

    private var detail: String {
        let time = LibraryQuery.timeLabel(note.changed)
        if simple { return time }
        var parts = [note.kind == .pdf ? "PDF" : uiText("common.note"), uiText("library.page_count", Int64(note.pages)), time]
        if showFolder && !note.folder.isEmpty { parts.append(FolderPath.label(note.folder)) }
        return parts.joined(separator: ", ")
    }
}

struct NoteContextMenu: View {
    let note: LocalNote
    var trash = false
    @Environment(Favorites.self) private var favorites
    @Environment(AppModel.self) private var model
    @Environment(Overlays.self) private var overlays
    @Environment(LibrarySelection.self) private var selection
    @Environment(\.libraryFlows) private var flows
    @Environment(\.openWindow) private var openWindow

    private var notes: [LocalNote] {
        guard selection.on, selection.ids.contains(note.id), selection.ids.count > 1 else { return [note] }
        let pool = trash ? model.trashed : model.notes
        return pool.filter { selection.ids.contains($0.id) }
    }

    var body: some View {
        let notes = self.notes
        let many = notes.count > 1
        if trash {
            Button(many ? uiText("library.restore_notes", Int64(notes.count)) : uiText("library.sel_restore")) { flows?.restore(notes); selection.end() }
            Button(many ? uiText("library.permanently_delete_notes.library", Int64(notes.count)) : uiText("library.sel_purge"), role: .destructive) { flows?.purge(notes); selection.end() }
        } else {
            Button(many ? uiText("library.move_notes", Int64(notes.count)) : uiText("library.sel_move")) { flows?.move(notes); selection.end() }
            let allFavorite = notes.allSatisfy { favorites.contains($0.id) }
            Button(allFavorite ? uiText("library.sel_unfav") : uiText("library.sel_fav")) {
                for n in notes where favorites.contains(n.id) == allFavorite { favorites.toggle(n.id) }
            }
            if !many {
                Button(uiText("새 창에서 열기")) {
                    DriveOnlyFlow(model: model, overlays: overlays).withContent(note) { openWindow(id: "main", value: $0.id) }
                }
                Divider()
                Button(uiText("c.rename")) { flows?.rename(note) }
                Button(uiText("library.save_pdf")) { DriveOnlyFlow(model: model, overlays: overlays).withContent(note) { PDFSaver.save($0) } }
            }
            if case .connected = model.link {
                Divider()
                DriveMarkToggle(notes: notes)
            }
            Divider()
            Button(many ? uiText("library.delete_notes", Int64(notes.count)) : uiText("pm.delete"), role: .destructive) { flows?.trash(notes); selection.end() }
        }
    }
}

struct FolderMenu: View {
    let path: String
    @Environment(\.libraryFlows) private var flows
    @Environment(AppModel.self) private var model

    var body: some View {
        Button(uiText("library.add_a_folder_here")) { flows?.addFolder(in: path) }
        Button(uiText("c.rename")) { flows?.renameFolder(path) }
        if case .connected = model.link {
            Divider()
            let around = model.driveMarks.folderMark(FolderPath.parent(path))
            Toggle(uiText(around == nil ? "drive.mark" : "drive.mark_by_folder"), isOn: Binding(
                get: { around != nil || model.driveMarks.folders.contains(path) },
                set: { flows?.markDrive(folder: path, on: $0) }))
                .disabled(around != nil)
        }
        Divider()
        Button(uiText("library.delete_folder.library"), role: .destructive) { flows?.removeFolder(path) }
    }
}

struct DriveMarkToggle: View {
    let notes: [LocalNote]
    @Environment(\.libraryFlows) private var flows
    @Environment(AppModel.self) private var model

    var body: some View {
        let marks = model.driveMarks
        let byFolder = notes.allSatisfy { marks.folderMark($0.folder) != nil }
        Toggle(uiText(byFolder ? "drive.mark_by_folder" : "drive.mark"), isOn: Binding(
            get: { notes.allSatisfy(marks.covers) },
            set: { flows?.markDrive(notes, on: $0) }))
            .disabled(byFolder)
    }
}

struct PickMark: View {
    let on: Bool
    var body: some View {
        ZStack {
            Circle().fill(on ? Pal.accent : Color.white.opacity(0.85))
            Circle().strokeBorder(on ? Pal.accent : Color(argb: 0xFF8A_90A0), lineWidth: 2)
            if on { Icon(name: "ic_check", size: 16, tint: Pal.paper) }
        }
        .frame(width: 26, height: 26)
        .accessibilityLabel(on ? uiText("library.selected") : uiText("library.not_selected"))
    }
}

struct SelectionBar: View {
    let notes: [LocalNote]
    let trash: Bool
    @Environment(LibrarySelection.self) private var selection
    @Environment(Favorites.self) private var favorites
    @Environment(AppModel.self) private var model
    @Environment(Overlays.self) private var overlays
    @Environment(\.libraryFlows) private var flows

    private var picked: [LocalNote] { notes.filter { selection.ids.contains($0.id) } }

    var body: some View {
        let picked = self.picked
        let any = !picked.isEmpty, one = picked.count == 1
        HStack(spacing: 2) {
            VStack(alignment: .leading, spacing: 2) {
                Text(any ? uiText("library.selected.library", "\(picked.count)") : uiText("library.select_notes")).font(.pen(15, true)).foregroundStyle(Pal.ink)
                Button(picked.count == notes.count && !notes.isEmpty ? uiText("pm.none") : uiText("pm.all")) {
                    if picked.count == notes.count { selection.ids = [] } else { selection.ids = Set(notes.map(\.id)) }
                }
                .buttonStyle(.plain).font(.pen(13)).foregroundStyle(Pal.accent)
            }
            .frame(width: 112, alignment: .leading)
            .padding(.leading, 18)
            if trash {
                item(uiText("library.sel_restore"), "ic_rotate_ccw", any) { flows?.restore(picked); selection.end() }
                item(uiText("library.sel_purge"), "ic_trash_2", any, danger: true) { flows?.purge(picked); selection.end() }
            } else {
                item(uiText("library.sel_move"), "ic_folder_input", any) { flows?.move(picked); selection.end() }
                let allFavorite = any && picked.allSatisfy { favorites.contains($0.id) }
                item(allFavorite ? uiText("library.sel_unfav") : uiText("library.sel_fav"), "ic_star", any) {
                    for n in picked where favorites.contains(n.id) == allFavorite { favorites.toggle(n.id) }
                    selection.end()
                }
                item(uiText("pm.delete"), "ic_trash_2", any) { flows?.trash(picked); selection.end() }
                item(uiText("c.rename"), "ic_pen_line", one) { if let n = picked.first { flows?.rename(n) }; selection.end() }
                item(uiText("menu.save_pdf"), "ic_file_down", one) {
                    if let n = picked.first { DriveOnlyFlow(model: model, overlays: overlays).withContent(n) { PDFSaver.save($0) } }
                    selection.end()
                }
            }
            Rectangle().fill(Pal.border).frame(width: 1, height: 36).padding(.horizontal, 6)
            item(uiText("c.done"), "ic_x", true) { selection.end() }.padding(.trailing, 8)
        }
        .frame(height: 76)
        .background(RoundedRectangle(cornerRadius: 22).fill(Pal.paper))
        .overlay(RoundedRectangle(cornerRadius: 22).strokeBorder(Pal.border, lineWidth: 1))
        .shadow(color: .black.opacity(0.16), radius: 10, y: 4)
    }

    private func item(_ label: String, _ icon: String, _ enabled: Bool, danger: Bool = false, _ run: @escaping () -> Void) -> some View {
        let tint = danger ? Pal.danger : Pal.ink
        return Button(action: run) {
            VStack(spacing: 5) {
                Icon(name: icon, size: 24, tint: tint)
                Text(label).font(.pen(12)).foregroundStyle(tint).lineLimit(1)
            }
            .frame(width: 78, height: 64)
            .contentShape(Rectangle())
        }
        .buttonStyle(RowStyle(radius: 16))
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.35)
        .help(label)
    }
}

extension View {
    func draggedNotes(_ note: LocalNote, enabled: Bool) -> some View { modifier(NoteDrag(note: note, enabled: enabled)) }

    func dropNotes(into folder: String) -> some View { modifier(NoteDrop(folder: folder)) }
}

private struct NoteDrag: ViewModifier {
    let note: LocalNote
    let enabled: Bool
    @Environment(LibrarySelection.self) private var selection

    func body(content: Content) -> some View {
        if enabled {
            content.draggable(NoteDrag.payload(note, selection)) {
                Text(selection.on && selection.ids.contains(note.id) && selection.ids.count > 1 ? uiText("library.notes", Int64(selection.ids.count)) : note.name)
                    .font(.pen(13, true)).foregroundStyle(Pal.ink)
                    .padding(.horizontal, 12).frame(height: 32)
                    .background(Capsule().fill(Pal.paper))
            }
        } else {
            content
        }
    }

    static func payload(_ note: LocalNote, _ selection: LibrarySelection) -> String {
        let ids = selection.on && selection.ids.contains(note.id) ? selection.ids.sorted() : [note.id]
        return "penlens-notes:" + ids.joined(separator: "\n")
    }
}

private struct NoteDrop: ViewModifier {
    let folder: String
    @Environment(AppModel.self) private var model
    @Environment(\.libraryFlows) private var flows
    @Environment(LibrarySelection.self) private var selection
    @State private var over = false

    func body(content: Content) -> some View {
        content
            .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(Pal.accent, lineWidth: 2).opacity(over ? 1 : 0))
            .dropDestination(for: String.self) { items, _ in
                let ids = Set(items.flatMap { item -> [String] in
                    guard item.hasPrefix("penlens-notes:") else { return [] }
                    return item.dropFirst("penlens-notes:".count).split(separator: "\n").map(String.init)
                })
                let notes = model.notes.filter { ids.contains($0.id) && $0.folder != folder }
                guard !notes.isEmpty, let flows else { return false }
                flows.moveInto(notes, folder: folder)
                selection.end()
                return true
            } isTargeted: { over = $0 }
    }
}

struct FolderTiles: View {
    @Environment(AppModel.self) private var model
    let folders: [String]
    let counts: [String: Int]
    let width: CGFloat
    let pick: (String) -> Void

    var body: some View {
        let gap: CGFloat = 12
        let columns = min(9, max(3, Int((width + gap) / (128 + gap))))
        let tile = floor((width - gap * CGFloat(columns - 1)) / CGFloat(columns))
        let rows = stride(from: 0, to: folders.count, by: columns).map { Array(folders[$0..<min($0 + columns, folders.count)]) }
        ForEach(rows.map { (key: "folders:" + $0[0], names: $0) }, id: \.key) { item in
            let row = item.names
            HStack(spacing: gap) {
                ForEach(row, id: \.self) { name in
                    Button { pick(name) } label: {
                        FolderTile(name: FolderPath.name(name), count: counts[name] ?? 0, size: tile, cloud: model.driveMarks.folders.contains(name))
                    }
                        .buttonStyle(PressStyle(radius: 16))
                        .contextMenu { FolderMenu(path: name) }
                        .dropNotes(into: name)
                }
                Spacer(minLength: 0)
            }
            .padding(.bottom, 12)
        }
    }
}

struct FolderTile: View {
    let name: String
    let count: Int
    let size: CGFloat
    var cloud = false

    var body: some View {
        let color = Pal.folders[0]
        ZStack(alignment: .topLeading) {
            Canvas { context, s in
                let w = s.width, h = s.height, r = min(w, h) * 0.12
                func shade(_ c: UInt32, _ f: Double) -> Color {
                    Color(.sRGB, red: Double((c >> 16) & 0xFF) / 255 * f, green: Double((c >> 8) & 0xFF) / 255 * f, blue: Double(c & 0xFF) / 255 * f)
                }
                func box(_ rect: CGRect, _ radius: CGFloat, _ fill: Color) {
                    context.fill(Path(roundedRect: rect, cornerRadius: radius), with: .color(fill))
                }
                box(CGRect(x: 0, y: h * 0.06, width: w * 0.48, height: h * 0.34), r * 0.7, shade(color, 0.82))
                box(CGRect(x: 0, y: h * 0.13, width: w, height: h * 0.87), r, shade(color, 0.82))
                box(CGRect(x: w * 0.16, y: h * 0.17, width: w * 0.62, height: h * 0.53), r * 0.5, Color(argb: 0xFFE9_ECF1))
                box(CGRect(x: w * 0.24, y: h * 0.11, width: w * 0.64, height: h * 0.59), r * 0.5, .white)
                box(CGRect(x: 0, y: h * 0.30, width: w, height: h * 0.70), r, Color(argb: color))
            }
            Text("\(count)").font(.pen(12)).foregroundStyle(textColor(color))
                .padding(.leading, 12).padding(.top, size * 0.30 + 8)
            if cloud {
                Icon(name: "ic_cloud", size: 16, tint: textColor(color))
                    .frame(maxWidth: .infinity, alignment: .trailing)
                    .padding(.trailing, 12).padding(.top, size * 0.30 + 9)
            }
            Text(name).font(.pen(size < 100 ? 13 : 15, true)).foregroundStyle(textColor(color)).lineLimit(2)
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomLeading)
                .padding(.leading, 12).padding(.trailing, 10).padding(.bottom, 12)
        }
        .frame(width: size, height: size)
        .accessibilityLabel(uiText("library.folder_with_notes", "\(name)", Int64(count)) + (cloud ? ", " + uiText("drive.mark") : ""))
    }

    private func textColor(_ argb: UInt32) -> Color {
        func luminance(_ argb: UInt32) -> Double {
            func linear(_ shift: UInt32) -> Double {
                let c = Double((argb >> shift) & 0xFF) / 255
                return c <= 0.04045 ? c / 12.92 : pow((c + 0.055) / 1.055, 2.4)
            }
            return 0.2126 * linear(16) + 0.7152 * linear(8) + 0.0722 * linear(0)
        }
        let dark: UInt32 = 0xFF20_2431
        let l = luminance(argb)
        return (l + 0.05) / (luminance(dark) + 0.05) >= 1.05 / (l + 0.05) ? Color(argb: dark) : .white
    }
}

actor Thumbnails {
    static let shared = Thumbnails()
    private final class Drawn { let image: NSImage?; init(_ image: NSImage?) { self.image = image } }
    private let cache: NSCache<NSString, Drawn> = {
        let cache = NSCache<NSString, Drawn>()
        cache.countLimit = 400
        cache.totalCostLimit = 192 << 20
        return cache
    }()

    func image(_ note: LocalNote, width: CGFloat, dark: Bool = false) async -> NSImage? {
        let pixels = Int(width * 2)
        let key = "\(note.id):\(note.drawnStamp):" + (note.driveOnly ? "cover" : "\(pixels)" + (dark ? ":dark" : "")) as NSString
        if let cached = cache.object(forKey: key) { return cached.image }
        let made: NSImage? = await Task.detached(priority: .utility) {
            if let cover = note.coverURL { return NSImage(contentsOf: cover) }
            let content = NoteContent(note: note)
            guard let slot = content.order.first, let cg = content.image(slot: slot, width: pixels, dark: dark) else { return nil }
            return NSImage(cgImage: cg, size: CGSize(width: CGFloat(cg.width) / 2, height: CGFloat(cg.height) / 2))
        }.value
        let bytes = made?.representations.reduce(0) { $0 + $1.pixelsWide * $1.pixelsHigh * 4 } ?? 0
        cache.setObject(Drawn(made), forKey: key, cost: bytes)
        return made
    }
}
