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
    static let tagPrefix = "\u{1}tag:"

    static func tag(_ name: String) -> String { tagPrefix + name }

    static func tagName(_ shelf: String) -> String? {
        shelf.hasPrefix(tagPrefix) ? String(shelf.dropFirst(tagPrefix.count)) : nil
    }

    static func isFolder(_ shelf: String) -> Bool { !reserved.contains(shelf) && !shelf.hasPrefix(tagPrefix) }

    static func here(_ shelf: String) -> String { isFolder(shelf) ? shelf : "" }

    static func up(_ shelf: String) -> String {
        isFolder(shelf) && shelf.contains("/") ? FolderPath.parent(shelf) : all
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
    var short: String {
        switch self {
        case .recent: uiText("최근 수정순")
        case .oldest: uiText("오래된 순")
        case .title: uiText("이름순")
        case .titleDesc: uiText("이름 역순")
        case .pages: uiText("library.sort_pages")
        }
    }
    var heading: String {
        switch self {
        case .recent: uiText("최근 수정한 노트")
        case .oldest: uiText("오래전에 수정한 노트")
        default: short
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
    static func apply(_ notes: [LocalNote], shelf: String, search: LibrarySearch, tags: [String: [String]],
                      textHits: [String: Int], favorites: Set<String>, pinTop: Bool,
                      sort: LibrarySort) -> (notes: [LocalNote], pinned: Set<String>) {
        let picked = pool(notes, shelf: shelf, searching: !search.isEmpty, tags: tags, favorites: favorites, sort: sort).filter { note in
            if search.isEmpty { return true }
            let noteTags = tags[note.id] ?? []
            if search.namesMatch(title: note.name, folder: note.folder, kind: note.kind == .pdf ? "PDF" : uiText("common.note"), tags: noteTags) { return true }
            return textHits[note.id] != nil && search.tagsMatch(noteTags)
        }
        let pinned: Set<String> = pinTop && shelf != Shelf.favorites ? favorites : []
        return (sorted(picked, sort: sort, pinned: pinned), pinned)
    }

    static func pool(_ notes: [LocalNote], shelf: String, searching: Bool, tags: [String: [String]], favorites: Set<String>,
                     sort: LibrarySort) -> [LocalNote] {
        switch shelf {
        case Shelf.all, Shelf.trash: return notes
        case Shelf.recent: return Array(notes.sorted { $0.changed > $1.changed }.prefix(40))
        case Shelf.favorites: return notes.filter { favorites.contains($0.id) }
        case Shelf.folders: return notes.filter { $0.folder.isEmpty }
        default:
            if let tag = Shelf.tagName(shelf) {
                let key = NoteTags.key(tag)
                return notes.filter { (tags[$0.id] ?? []).contains { NoteTags.key($0) == key } }
            }
            return notes.filter { searching ? FolderPath.within($0.folder, shelf) : $0.folder == shelf }
        }
    }

    static func sorted(_ notes: [LocalNote], sort: LibrarySort, pinned: Set<String>) -> [LocalNote] {
        let locale = InterfaceLanguage.shared.locale
        func titleOrder(_ a: LocalNote, _ b: LocalNote) -> ComparisonResult {
            a.name.precomposedStringWithCanonicalMapping.compare(b.name.precomposedStringWithCanonicalMapping,
                                                                options: [.caseInsensitive, .numeric, .widthInsensitive], locale: locale)
        }
        return notes.sorted { a, b in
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
    }

    static func sections(_ notes: [LocalNote], pinned: Set<String>, byDate: Bool, heading: String?, now: Date = Date()) -> [(title: String?, notes: [LocalNote])] {
        let calendar = Calendar.current
        let today = calendar.startOfDay(for: now)
        let year = calendar.component(.year, from: now)
        func label(_ note: LocalNote) -> String? {
            if pinned.contains(note.id) { return uiText("library.favorites") }
            guard byDate else { return heading }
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

    static func ago(_ date: Date, now: Date = Date()) -> String {
        let seconds = now.timeIntervalSince(date)
        if seconds < 60 { return uiText("방금") }
        if seconds >= 7 * 86_400 { return timeLabel(date, now: now) }
        return RelativeTime.formatter(locale: InterfaceLanguage.shared.locale, style: .full, numeric: true)
            .localizedString(for: date, relativeTo: now)
    }

    static func detail(_ note: LocalNote, hit: Int?) -> String {
        if let hit { return uiText("%@쪽에서 찾음", "\(hit + 1)") }
        return ago(note.changed) + " / " + uiText("library.page_count", Int64(note.pages))
    }
}

@MainActor @Observable
final class LibraryTextSearch {
    private(set) var hits: [String: Int] = [:]
    private(set) var busy = false
    @ObservationIgnored private var task: Task<Void, Never>?
    @ObservationIgnored private var run = 0
    @ObservationIgnored private var asked: (LibrarySearch, [String])?

    func update(_ search: LibrarySearch, notes: [LocalNote], library: NoteLibrary, force: Bool = false) {
        let ids = notes.map(\.searchStamp)
        if !force, let asked, asked.0 == search, asked.1 == ids { return }
        if asked?.0 != search { hits = [:] }
        asked = (search, ids)
        task?.cancel()
        run += 1
        guard search.searchesText else { busy = false; hits = [:]; return }
        busy = true
        let mine = run
        let owner = Owner(self)
        task = Task {
            try? await Task.sleep(for: .milliseconds(250))
            guard !Task.isCancelled else { return }
            let found = await LibraryTextIndex.shared.search(search, in: notes, library: library) { partial in
                Task { @MainActor in owner.take(partial, run: mine, done: false) }
            }
            if let found { owner.take(found, run: mine, done: true) }
        }
    }

    private func take(_ found: [TextHit], run: Int, done: Bool) {
        guard self.run == run else { return }
        hits = Self.map(found)
        if done { busy = false }
    }

    private final class Owner: @unchecked Sendable {
        weak var search: LibraryTextSearch?
        init(_ search: LibraryTextSearch) { self.search = search }
        @MainActor func take(_ found: [TextHit], run: Int, done: Bool) { search?.take(found, run: run, done: done) }
    }

    func clear() {
        task?.cancel()
        run += 1
        asked = nil
        hits = [:]
        busy = false
    }

    private static func map(_ hits: [TextHit]) -> [String: Int] {
        Dictionary(hits.map { ($0.id, $0.position) }, uniquingKeysWith: { first, _ in first })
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
    let open: (LocalNote, Int?) -> Void
    var importer: PDFImporter? = nil

    @AppStorage("view") private var layoutRaw = LibraryLayout.large.rawValue
    @AppStorage("sort") private var sortRaw = LibrarySort.recent.rawValue
    @AppStorage("group-by-date") private var grouped = true
    @AppStorage("favorites-top") private var favoritesTop = false
    @AppStorage("library-rail") private var railShown = true
    @State private var query = ""
    @State private var text = LibraryTextSearch()
    @State private var selection = LibrarySelection()
    @FocusState private var searchFocused: Bool
    @State private var frames: [String: CGRect] = [:]
    @State private var box: CGRect?
    @State private var boxBase: Set<String>?
    @State private var dropping = false
    @State private var sortFrame: CGRect = .zero
    @State private var shownMemo = Memo<ShownKey, Shown>()

    private struct ShownKey: Equatable {
        let notes: [LocalNote]
        let shelf: String
        let search: LibrarySearch
        let tags: [String: [String]]
        let hits: [String: Int]
        let favorites: Set<String>
        let pinTop: Bool
        let sort: LibrarySort
        let language: String
    }

    private struct Shown {
        let notes: [LocalNote]
        let pinned: Set<String>
        let listCount: Int
    }

    private var flows: LibraryFlows {
        LibraryFlows(model: model, overlays: overlays, shelf: $shelf, open: { open($0, nil) }, importer: importer)
    }
    private var trash: Bool { shelf == Shelf.trash }
    private var search: LibrarySearch { LibrarySearch(query) }
    private var layout: LibraryLayout { LibraryLayout(rawValue: layoutRaw) ?? .large }
    private var sort: LibrarySort { LibrarySort(rawValue: sortRaw) ?? .recent }

    var body: some View {
        HStack(spacing: 0) {
            if railShown {
                LibrarySidebar(shelf: $shelf, onPick: { selection.end() }, openNote: { open($0, nil) })
                    .frame(width: SidebarRow.sidebar)
                    .transition(.move(edge: .leading))
                Rectangle().fill(Pal.border).frame(width: 1)
            }
            main
        }
        .background(Pal.bg)
        .environment(\.libraryFlows, flows)
        .environment(selection)
        .onChange(of: shelf) { selection.end(); refreshText() }
        .onChange(of: query) { refreshText() }
        .onChange(of: model.notes) { refreshText() }
        .onChange(of: model.trashed) { refreshText() }
        .onChange(of: model.noteTags) { refreshText() }
        .onDisappear { overlays.noticeLift = 0; text.clear() }
        .onAppear { backRouter?.set("library") { stepBack() } }
        .onDisappear { backRouter?.remove("library") }
        .background {
            Group {
                Button("") { stepBack() }.keyboardShortcut("[")
                Button("") { toggleRail() }.keyboardShortcut("s", modifiers: [.control, .command])
                Button("") { searchFocused = true }.keyboardShortcut("f")
                Button("") { selectAll() }.keyboardShortcut("a").disabled(searchFocused || overlays.dialog != nil)
                Button("") { deletePicked() }.keyboardShortcut(.delete, modifiers: [])
                    .disabled(searchFocused || overlays.dialog != nil || !selection.on || selection.ids.isEmpty)
            }
            .opacity(0).allowsHitTesting(false)
        }
    }

    @Environment(\.accessibilityReduceMotion) private var still
    private func toggleRail() { withAnimation(still ? nil : Motion.settle) { railShown.toggle() } }

    @discardableResult
    private func stepBack() -> Bool {
        if selection.on { selection.end(); return true }
        if !query.isEmpty || searchFocused { clearSearch(); return true }
        guard shelf != Shelf.all else { return false }
        shelf = Shelf.up(shelf)
        return true
    }

    private func clearSearch() {
        query = ""
        searchFocused = false
    }

    private func refreshText() {
        let source = trash ? model.trashed : model.notes
        let notes = LibraryQuery.sorted(LibraryQuery.pool(source, shelf: shelf, searching: true, tags: model.noteTags,
                                                          favorites: favorites.ids, sort: sort), sort: sort, pinned: [])
        text.update(search, notes: notes, library: model.library)
    }

    private var visible: (notes: [LocalNote], pinned: Set<String>) {
        let shown = memoShown
        return (shown.notes, shown.pinned)
    }

    private var memoShown: Shown {
        let key = trash
            ? ShownKey(notes: model.trashed, shelf: shelf, search: search, tags: model.noteTags, hits: text.hits,
                       favorites: [], pinTop: false, sort: .recent, language: InterfaceLanguage.shared.locale.identifier)
            : ShownKey(notes: model.notes, shelf: shelf, search: search, tags: model.noteTags, hits: text.hits,
                       favorites: favorites.ids, pinTop: favoritesTop, sort: sort, language: InterfaceLanguage.shared.locale.identifier)
        let trash = self.trash
        return shownMemo.value(key) {
            let found = LibraryQuery.apply(key.notes, shelf: key.shelf, search: key.search, tags: key.tags, textHits: key.hits,
                                           favorites: key.favorites, pinTop: key.pinTop, sort: key.sort)
            let count = trash ? key.notes.count
                : LibraryQuery.pool(key.notes, shelf: key.shelf, searching: false, tags: key.tags, favorites: key.favorites, sort: key.sort).count
            return Shown(notes: found.notes, pinned: found.pinned, listCount: count)
        }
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
        open(note, search.isEmpty ? nil : text.hits[note.id])
    }

    private func selectAll() {
        let ids = visible.notes.map(\.id)
        guard !ids.isEmpty else { return }
        selection.set(Set(ids))
    }

    private func deletePicked() {
        let pool = trash ? model.trashed : model.notes
        let picked = pool.filter { selection.ids.contains($0.id) }
        guard !picked.isEmpty else { return }
        let end = { selection.end() }
        if trash { flows.purge(picked, done: end) } else { flows.trash(picked, done: end) }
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
        if let tag = Shelf.tagName(shelf) { return "#" + tag }
        switch shelf {
        case Shelf.all: return uiText("library.all")
        case Shelf.folders: return uiText("폴더 없는 노트")
        case Shelf.recent: return uiText("library.recent")
        case Shelf.favorites: return uiText("library.favorites")
        case Shelf.trash: return uiText("library.trash")
        default: return FolderPath.name(shelf)
        }
    }

    private var subfolders: [String] {
        guard Shelf.isFolder(shelf), search.isEmpty else { return [] }
        return FolderPath.children(shelf, in: model.folders)
    }

    private var main: some View {
        let memo = memoShown
        let shown = (notes: memo.notes, pinned: memo.pinned)
        let listCount = memo.listCount
        return VStack(spacing: 0) {
            Group {
                if selection.on {
                    SelectionHeader(notes: shown.notes, trash: trash)
                } else {
                    header(count: listCount, any: !shown.notes.isEmpty)
                }
            }
            .frame(height: 66)
            .padding(.top, titleInset)
            .background(selection.on ? Pal.active : Pal.bg)
            GeometryReader { geometry in
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 0) {
                        content(shown, width: geometry.size.width - 44, height: geometry.size.height)
                    }
                    .frame(maxWidth: .infinity, alignment: .topLeading)
                    .padding(.horizontal, 22)
                    .padding(.bottom, 40)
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
        .animation(.easeOut(duration: 0.18), value: selection.on)
    }

    private func header(count: Int, any: Bool) -> some View {
        GeometryReader { geometry in
            let width = geometry.size.width
            HStack(spacing: 8) {
                IconButton(icon: "ic_panel_left", help: uiText(railShown ? "library.hide_sidebar_s" : "library.show_sidebar_s"), box: 36, size: 20) { toggleRail() }
                if Shelf.isFolder(shelf) {
                    let up = Shelf.up(shelf)
                    IconButton(icon: "ic_arrow_left", help: up == Shelf.all ? uiText("%@(으)로 (Esc)", uiText("library.all")) : uiText("library.back_to_esc", "\(FolderPath.name(up))"), box: 36, size: 20) {
                        shelf = up
                    }
                }
                VStack(alignment: .leading, spacing: 0) {
                    if Shelf.isFolder(shelf) {
                        let parent = FolderPath.parent(shelf)
                        Text(parent.isEmpty ? uiText("library.folder_heading") : FolderPath.label(parent))
                            .font(.system(size: 11)).foregroundStyle(Pal.muted).lineLimit(1).truncationMode(.head)
                    }
                    HStack(spacing: 8) {
                        Text(title).font(.system(size: 20, weight: .bold)).foregroundStyle(Pal.ink).lineLimit(1).truncationMode(.middle)
                            .layoutPriority(1)
                        Text("\(count)").font(.system(size: 11, weight: .bold)).foregroundStyle(Pal.muted)
                            .padding(.horizontal, 6).frame(minWidth: 26, minHeight: 18)
                            .background(RoundedRectangle(cornerRadius: 9).fill(Pal.neutral))
                            .accessibilityLabel(uiText("library.notes", Int64(count)))
                    }
                }
                .padding(.leading, 4)
                Spacer(minLength: 8)
                searchField(width: min(220, max(140, width * 0.2)))
                if trash {
                    sortButton(compact: width < 760, viewOnly: true)
                    if !model.trashed.isEmpty {
                        BarButton(label: uiText("library.empty"), icon: "ic_trash_2", kind: .danger, help: uiText("library.empty_trash.library")) { flows.emptyTrash() }
                    }
                } else {
                    sortButton(compact: width < 760, viewOnly: false)
                    BarButton(label: uiText("library.import"), icon: "ic_file_input", compact: width < 760,
                              help: uiText("library.import_pdf") + "\n" + uiText("PDF 파일이나 폴더를 고르세요. 폴더를 고르면 그 안의 PDF를 모두 가져와요.")) { flows.importPDFs() }
                    newNoteButton(compact: width < 680)
                }
                IconButton(icon: "ic_square_check", help: uiText("고르기 (⌘A로 모두)"), box: 36, size: 20) { selection.start() }
                    .disabled(!any)
            }
            .padding(.horizontal, 20)
            .frame(maxHeight: .infinity)
        }
    }

    private func searchField(width: CGFloat) -> some View {
        HStack(spacing: 6) {
            Icon(name: "ic_search", size: 16, tint: Pal.quiet)
            TextField("", text: $query, prompt: Text(uiText("제목, 태그, 글 찾기")).foregroundStyle(Pal.quiet))
                .textFieldStyle(.plain)
                .font(.pen(13))
                .foregroundStyle(Pal.ink)
                .focused($searchFocused)
                .onExitCommand { clearSearch() }
            if !query.isEmpty {
                Button { clearSearch() } label: {
                    Icon(name: "ic_x", size: 14, tint: Pal.quiet).frame(width: 20, height: 20).contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .help(uiText("검색 지우기 (Esc)"))
                .accessibilityLabel(uiText("검색 지우기"))
            }
        }
        .padding(.leading, 10).padding(.trailing, 8)
        .frame(width: width, height: 36)
        .background(RoundedRectangle(cornerRadius: 8).fill(Pal.neutral))
        .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(searchFocused ? Pal.accent : .clear, lineWidth: 1))
        .help(uiText("제목, 폴더, 태그(#시험), 노트 안의 글을 찾아요. (⌘F)"))
    }

    private func sortButton(compact: Bool, viewOnly: Bool) -> some View {
        BarButton(label: viewOnly ? uiText("library.view") : sort.short, icon: viewOnly ? "ic_layout_grid" : "ic_sort", compact: compact, chevron: true,
                  help: viewOnly ? uiText("library.view") : uiText("정렬과 보기")) {
            overlays.show(sortMenu(sortFrame, viewOnly: viewOnly))
        }
        .anchor($sortFrame)
    }

    private func newNoteButton(compact: Bool) -> some View {
        BarButton(label: uiText("library.new_note"), icon: "ic_plus", kind: .primary, compact: compact,
                  help: uiText("library.new_note_n") + "\n" + uiText("오른쪽 클릭이나 ⇧⌘N으로 용지와 넘기는 방향을 골라 만들어요.")) { flows.newNote() }
            .keyboardShortcut("n")
            .accessibilityAction(named: uiText("새 노트 스타일")) { flows.newNoteStyled() }
            .contextMenu {
                Button(uiText("library.new_note")) { flows.newNote() }
                Button(uiText("새 노트 스타일")) { flows.newNoteStyled() }
            }
            .background {
                Button("") { flows.newNoteStyled() }.keyboardShortcut("n", modifiers: [.command, .shift]).hidden()
            }
    }

    private func sortMenu(_ frame: CGRect, viewOnly: Bool) -> MenuSpec {
        let views = LibraryLayout.allCases.map { option in
            MenuEntry(label: option.title, chosen: option == layout) { layoutRaw = option.rawValue }
        }
        if viewOnly { return MenuSpec(anchor: frame, groups: [views], width: 240) }
        return MenuSpec(anchor: frame, groups: [
            LibrarySort.allCases.map { option in MenuEntry(label: option.title, chosen: option == sort) { sortRaw = option.rawValue } },
            views,
            [MenuEntry(label: uiText("library.group_by_date"), enabled: sort.byDate, checked: grouped) { grouped.toggle() },
             MenuEntry(label: uiText("library.fav_top"), checked: favoritesTop) { favoritesTop.toggle() }],
        ], width: 268)
    }

    @ViewBuilder
    private func content(_ shown: (notes: [LocalNote], pinned: Set<String>), width: CGFloat, height: CGFloat) -> some View {
        let folders = subfolders
        if !search.isEmpty {
            resultRow(count: shown.notes.count)
        }
        if !folders.isEmpty {
            FolderRows(folders: folders, counts: FolderPath.counts(model.notes.map(\.folder)), width: width) { shelf = $0 }
                .padding(.top, 16)
        }
        if shown.notes.isEmpty && folders.isEmpty {
            empty.frame(maxWidth: .infinity).frame(minHeight: max(0, height - (search.isEmpty ? 80 : 140)))
        } else if !shown.notes.isEmpty {
            let heading: String? = search.isEmpty ? (folders.isEmpty ? sort.heading : uiText("common.note")) : nil
            let sections = search.isEmpty
                ? LibraryQuery.sections(shown.notes, pinned: shown.pinned, byDate: grouped && sort.byDate && !trash, heading: trash ? nil : heading)
                : [(title: nil, notes: shown.notes)]
            let tags = model.noteTags
            let keyed = sections.enumerated().map { (key: "section:" + $0.element.notes[0].id, section: $0.element) }
            ForEach(keyed, id: \.key) { item in
                let section = item.section
                if let heading = section.title {
                    Text(heading).font(.system(size: 13, weight: .medium)).foregroundStyle(Pal.muted)
                        .padding(.top, 16).padding(.bottom, 16)
                        .accessibilityAddTraits(.isHeader)
                } else {
                    Color.clear.frame(height: 16)
                }
                let hits = search.isEmpty ? [:] : text.hits
                switch layout {
                case .large, .small:
                    NoteGrid(notes: section.notes, small: layout == .small, width: width, trash: trash, tags: tags, hits: hits, open: press)
                case .list, .simple:
                    ForEach(section.notes, id: \.id) { note in
                        NoteItemRow(note: note, simple: layout == .simple, trash: trash, tags: tags[note.id] ?? [], hit: hits[note.id],
                                    showFolder: !Shelf.isFolder(shelf) || !search.isEmpty) { press(note) }
                    }
                }
            }
        }
    }

    private func resultRow(count: Int) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 8) {
                Text(uiText("“%@” 검색 결과", query.trimmingCharacters(in: .whitespaces)))
                    .font(.system(size: 14, weight: .medium)).foregroundStyle(Pal.ink).lineLimit(1).truncationMode(.middle)
                Text(uiText("%@개", "\(count)")).font(.system(size: 13, weight: .medium)).foregroundStyle(Pal.quiet)
                if text.busy {
                    ProgressView().controlSize(.mini)
                    Text(uiText("글에서 찾는 중")).font(.system(size: 12)).foregroundStyle(Pal.quiet)
                }
            }
            Rectangle().fill(Pal.border).frame(height: 1)
        }
        .padding(.top, 15)
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder private var empty: some View {
        if !search.isEmpty {
            if !text.busy {
                EmptyState(icon: "ic_search", title: uiText("검색 결과가 없어요"),
                           message: uiText("다른 검색어를 입력하거나 검색어를 지워\n모든 노트를 다시 확인하세요.")) {
                    ActionButton(label: uiText("검색 지우기"), icon: "ic_x") { clearSearch() }
                }
            }
        } else if trash {
            EmptyState(icon: "ic_trash_2", title: uiText("휴지통이 비었어요"), message: uiText("지운 노트는 여기에 모였다가 복원하거나 영구 삭제할 수 있어요."))
        } else if shelf == Shelf.favorites {
            EmptyState(icon: "ic_star", title: uiText("즐겨찾기한 노트가 없어요"), message: uiText("노트를 오른쪽 클릭해 즐겨찾기를 누르세요."))
        } else if Shelf.isFolder(shelf) {
            EmptyState(icon: "ic_folder", title: uiText("이 폴더에 노트가 없어요"), message: uiText("새 노트를 만들거나 PDF를 가져오면 이 폴더에 들어가요.")) {
                ActionButton(label: uiText("library.new_note"), icon: "ic_plus", kind: .primary) { flows.newNote() }
                ActionButton(label: uiText("library.import")) { flows.importPDFs() }
            }
        } else if shelf == Shelf.folders {
            EmptyState(icon: "ic_files", title: uiText("폴더 없는 노트가 없어요"), message: uiText("모든 노트가 폴더에 들어 있어요."))
        } else if let tag = Shelf.tagName(shelf) {
            EmptyState(icon: "ic_notebook_text", title: uiText("#%@ 태그가 붙은 노트가 없어요", tag), message: uiText("노트를 오른쪽 클릭해 태그를 붙이세요."))
        } else {
            EmptyState(icon: "ic_notebook_pen", title: uiText("아직 노트가 없어요"), message: uiText("첫 노트를 만들거나 PDF를 가져와 시작하세요.")) {
                ActionButton(label: uiText("library.new_note"), icon: "ic_plus", kind: .primary) { flows.newNote() }
                ActionButton(label: uiText("library.import")) { flows.importPDFs() }
            }
        }
    }
}

struct BarButton: View {
    enum Kind { case normal, primary, danger, dangerFill }
    let label: String
    var icon: String? = nil
    var kind: Kind = .normal
    var compact = false
    var chevron = false
    var help: String? = nil
    let action: () -> Void
    @Environment(\.isEnabled) private var enabled
    @State private var hovering = false

    private var colors: (fg: Color, bg: Color) {
        switch kind {
        case .normal: (Pal.ink, Pal.neutral)
        case .primary: (.white, Pal.action)
        case .danger: (Pal.danger, Pal.dangerBg)
        case .dangerFill: (.white, Pal.dangerFill)
        }
    }

    var body: some View {
        let (fg, bg) = colors
        Button(action: action) {
            HStack(spacing: 6) {
                if let icon { Icon(name: icon, size: 18, tint: fg) }
                if !compact || icon == nil {
                    Text(label).font(.system(size: 12, weight: .semibold)).foregroundStyle(fg).lineLimit(1).fixedSize()
                }
                if chevron && !compact { Icon(name: "ic_chevron_down", size: 16, tint: Pal.muted) }
            }
            .padding(.horizontal, compact ? 6 : 11)
            .frame(minWidth: compact ? 30 : nil, minHeight: 30, maxHeight: 30)
            .background(RoundedRectangle(cornerRadius: 8).fill(bg))
            .overlay(RoundedRectangle(cornerRadius: 8).fill(hovering && enabled ? Pal.hover : .clear))
            .contentShape(RoundedRectangle(cornerRadius: 8))
        }
        .buttonStyle(PressStyle(radius: 8, gives: true))
        .opacity(enabled ? 1 : 0.4)
        .onHover { hovering = $0 }
        .help(help ?? label)
        .accessibilityLabel(label)
        .accessibilityHint(help ?? "")
    }
}

struct SelectionHeader: View {
    let notes: [LocalNote]
    let trash: Bool
    @Environment(LibrarySelection.self) private var selection
    @Environment(Favorites.self) private var favorites
    @Environment(\.libraryFlows) private var flows

    var body: some View {
        let picked = notes.filter { selection.ids.contains($0.id) }
        let any = !picked.isEmpty, one = picked.count == 1
        GeometryReader { geometry in
            let compact = geometry.size.width < 760
            HStack(spacing: 8) {
                Text(any ? uiText("library.selected.library", "\(picked.count)") : uiText("library.select_notes"))
                    .font(.system(size: 15, weight: .bold)).foregroundStyle(Pal.ink).lineLimit(1).fixedSize()
                Spacer(minLength: 8)
                let all = picked.count == notes.count && !notes.isEmpty
                BarButton(label: all ? uiText("pm.none") : uiText("모두 선택"), help: uiText("모두 선택 (⌘A)")) {
                    if all { selection.ids = [] } else { selection.set(Set(notes.map(\.id))) }
                }
                if trash {
                    BarButton(label: uiText("library.sel_restore"), icon: "ic_rotate_ccw", compact: compact) { flows?.restore(picked) { selection.end() } }
                        .disabled(!any)
                    BarButton(label: uiText("library.sel_purge"), icon: "ic_trash_2", kind: .dangerFill) { flows?.purge(picked) { selection.end() } }
                        .disabled(!any)
                } else {
                    BarButton(label: uiText("library.sel_move"), icon: "ic_folder_input", compact: compact) { flows?.move(picked) { selection.end() } }
                        .disabled(!any)
                    let allFavorite = any && picked.allSatisfy { favorites.contains($0.id) }
                    BarButton(label: allFavorite ? uiText("library.sel_unfav") : uiText("library.sel_fav"), icon: "ic_star", compact: compact) {
                        for n in picked where favorites.contains(n.id) == allFavorite { favorites.toggle(n.id) }
                        selection.end()
                    }
                    .disabled(!any)
                    BarButton(label: uiText("PDF로 저장"), icon: "ic_file_down", compact: compact) { flows?.savePDFs(picked) { selection.end() } }
                        .disabled(!any)
                    if one {
                        BarButton(label: uiText("c.rename"), icon: "ic_pen_line", compact: compact) {
                            if let n = picked.first { flows?.rename(n) }
                            selection.end()
                        }
                    }
                    BarButton(label: uiText("pm.delete"), icon: "ic_trash_2", kind: .dangerFill, help: uiText("pm.delete") + " (Delete)") {
                        flows?.trash(picked) { selection.end() }
                    }
                    .disabled(!any)
                }
                BarButton(label: uiText("c.done"), kind: .primary, help: uiText("c.done") + " (Esc)") { selection.end() }
            }
            .padding(.horizontal, 20)
            .frame(maxHeight: .infinity)
        }
    }
}

struct NoteGrid: View {
    let notes: [LocalNote]
    let small: Bool
    let width: CGFloat
    var trash = false
    var tags: [String: [String]] = [:]
    var hits: [String: Int] = [:]
    let open: (LocalNote) -> Void

    var body: some View {
        let gap: CGFloat = small ? 16 : 20
        let minimum: CGFloat = small ? 132 : 188
        let columns = max(1, Int((width + gap) / (minimum + gap)))
        let cell = floor((width - gap * CGFloat(columns - 1)) / CGFloat(columns))
        let rows = stride(from: 0, to: notes.count, by: columns).map { Array(notes[$0..<min($0 + columns, notes.count)]) }
        ForEach(rows.map { (key: "row:" + $0[0].id, notes: $0) }, id: \.key) { item in
            HStack(alignment: .top, spacing: gap) {
                ForEach(item.notes, id: \.id) { note in
                    NoteCell(note: note, cell: cell, small: small, trash: trash, tags: tags[note.id] ?? [], hit: hits[note.id]) { open(note) }
                }
                Spacer(minLength: 0)
            }
            .padding(.bottom, gap)
        }
    }
}

struct TagLabel: View {
    let tags: [String]
    var size: CGFloat = 12
    @Environment(AppModel.self) private var model
    var body: some View {
        if let first = tags.first {
            HStack(spacing: 3) {
                Text("#" + first).foregroundStyle(Pal.tagInk(first, model.tagColors)).lineLimit(1).truncationMode(.tail)
                if tags.count > 1 { Text("+\(tags.count - 1)").foregroundStyle(Pal.quiet).fixedSize() }
            }
            .font(.system(size: size, weight: .medium))
            .accessibilityLabel(tags.map { "#" + $0 }.joined(separator: " "))
        }
    }
}

struct FavoriteStar: View {
    var size: CGFloat = 12
    var body: some View {
        StarShape().fill(Color(argb: 0xFFF2_B53A)).frame(width: size, height: size)
            .accessibilityLabel(uiText("library.favorites"))
    }
}

private struct StarShape: Shape {
    func path(in rect: CGRect) -> Path {
        let center = CGPoint(x: rect.midX, y: rect.midY + rect.height * 0.04)
        let outer = min(rect.width, rect.height) / 2, inner = outer * 0.45
        var path = Path()
        for i in 0..<10 {
            let r = i.isMultiple(of: 2) ? outer : inner
            let angle = -Double.pi / 2 + Double(i) * Double.pi / 5
            let point = CGPoint(x: center.x + r * cos(angle), y: center.y + r * sin(angle))
            if i == 0 { path.move(to: point) } else { path.addLine(to: point) }
        }
        path.closeSubpath()
        return path
    }
}

private struct PageMarks: View {
    let note: LocalNote
    let picking: Bool
    let picked: Bool

    var body: some View {
        ZStack {
            if note.kind == .pdf {
                Text(verbatim: "PDF").font(.system(size: 10, weight: .bold)).foregroundStyle(Pal.ink)
                    .padding(.horizontal, 7).frame(height: 20)
                    .background(RoundedRectangle(cornerRadius: 6).fill(Pal.bg.opacity(0.85)))
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading).padding(10)
            }
            if note.driveOnly {
                Icon(name: "ic_cloud_download", size: 16, tint: Pal.ink)
                    .frame(width: 28, height: 20)
                    .background(RoundedRectangle(cornerRadius: 6).fill(Pal.bg.opacity(0.85)))
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing).padding(10)
            }
            if picking && picked {
                PickMark(on: true)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing).padding(10)
            }
        }
    }
}

struct NoteCell: View {
    let note: LocalNote
    let cell: CGFloat
    let small: Bool
    var trash = false
    var tags: [String] = []
    var hit: Int? = nil
    let open: () -> Void
    @Environment(Favorites.self) private var favorites
    @Environment(LibrarySelection.self) private var selection
    @State private var thumbnail: NSImage?
    @State private var hovering = false
    @Environment(\.colorScheme) private var scheme
    @AppStorage(NoteDark.key) private var noteDark = true
    private var dark: Bool { scheme == .dark && noteDark }

    var body: some View {
        let picked = selection.on && selection.ids.contains(note.id)
        let pageHeight = (cell * 1.11).rounded()
        let spoken: String = note.name + ", " + LibraryQuery.detail(note, hit: hit) + (note.kind == .pdf ? ", PDF" : "")
            + (note.driveOnly ? uiText("library.on_drive_only") : "")
        let drawKey: String = note.id + note.drawnStamp + (small ? "s" : "l") + (note.driveOnly ? "d" : "") + (dark ? "/dark" : "")
        VStack(spacing: 0) {
            ZStack(alignment: .topLeading) {
                Pal.paper.opacity(0.96)
                if let thumbnail {
                    Image(nsImage: thumbnail).resizable().interpolation(.high).aspectRatio(contentMode: .fill)
                        .frame(width: cell, height: pageHeight, alignment: .top).clipped()
                }
                PageMarks(note: note, picking: selection.on, picked: picked)
            }
            .frame(width: cell, height: pageHeight)
            .clipped()
            Rectangle().fill(Pal.border).frame(height: 1)
            VStack(alignment: .leading, spacing: small ? 2 : 4) {
                HStack(spacing: 6) {
                    Text(note.name).font(.system(size: small ? 13 : 15, weight: .bold)).foregroundStyle(Pal.ink)
                        .lineLimit(1).truncationMode(.tail)
                    Spacer(minLength: 0)
                    if favorites.contains(note.id) { FavoriteStar() }
                }
                HStack(spacing: 6) {
                    Text(LibraryQuery.detail(note, hit: hit)).font(.system(size: 12))
                        .foregroundStyle(hit == nil ? Pal.muted : Pal.brim).lineLimit(1)
                    Spacer(minLength: 0)
                    TagLabel(tags: tags)
                }
            }
            .padding(.horizontal, small ? 10 : 14)
            .padding(.top, small ? 9 : 12)
            .frame(width: cell, height: small ? 58 : 72, alignment: .topLeading)
        }
        .frame(width: cell)
        .background(Pal.paper)
        .clipShape(RoundedRectangle(cornerRadius: 12))
        .overlay(RoundedRectangle(cornerRadius: 12)
            .strokeBorder(picked ? Pal.accent : hovering ? Pal.quiet.opacity(0.6) : Pal.border, lineWidth: picked ? 2 : 1))
        .contentShape(RoundedRectangle(cornerRadius: 12))
        .onHover { hovering = $0 }
        .onTapGesture(perform: open)
        .noteFrame(note.id)
        .contextMenu { NoteContextMenu(note: note, trash: trash) }
        .draggedNotes(note, enabled: !trash)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
        .accessibilityAddTraits(picked ? .isSelected : [])
        .accessibilityAction { open() }
        .accessibilityLabel(spoken)
        .task(id: drawKey) {
            thumbnail = await Thumbnails.shared.image(note, width: small ? 198 : 278, dark: dark)
        }
    }
}

struct NoteItemRow: View {
    let note: LocalNote
    let simple: Bool
    var trash = false
    var tags: [String] = []
    var hit: Int? = nil
    let showFolder: Bool
    let open: () -> Void
    @Environment(Favorites.self) private var favorites
    @Environment(LibrarySelection.self) private var selection
    @State private var thumbnail: NSImage?
    @Environment(\.colorScheme) private var scheme
    @AppStorage(NoteDark.key) private var noteDark = true
    private var dark: Bool { scheme == .dark && noteDark }

    var body: some View {
        let picked = selection.on && selection.ids.contains(note.id)
        HStack(spacing: 0) {
            if simple {
                Icon(name: note.kind == .pdf ? "ic_file_text" : "ic_notebook_text", size: 20, tint: Pal.muted).padding(.leading, 6)
            } else {
                ZStack {
                    Pal.paper
                    if let thumbnail {
                        Image(nsImage: thumbnail).resizable().aspectRatio(contentMode: .fill)
                            .frame(width: 56, height: 62, alignment: .top).clipped()
                    }
                }
                .frame(width: 56, height: 62)
                .clipShape(RoundedRectangle(cornerRadius: 8))
                .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Pal.border, lineWidth: 1))
            }
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 6) {
                    Text(note.name).font(.system(size: simple ? 13 : 15, weight: .bold)).foregroundStyle(Pal.ink).lineLimit(1)
                    if favorites.contains(note.id) { FavoriteStar() }
                    if note.kind == .pdf && !simple {
                        Text(verbatim: "PDF").font(.system(size: 10, weight: .bold)).foregroundStyle(Pal.muted)
                            .padding(.horizontal, 5).frame(height: 16)
                            .background(RoundedRectangle(cornerRadius: 4).fill(Pal.neutral))
                    }
                }
                if !simple {
                    Text(detail).font(.system(size: 12)).foregroundStyle(hit == nil ? Pal.muted : Pal.brim).lineLimit(1)
                }
            }
            .padding(.leading, 14)
            Spacer(minLength: 8)
            if simple { Text(LibraryQuery.detail(note, hit: hit)).font(.system(size: 12)).foregroundStyle(hit == nil ? Pal.muted : Pal.brim).lineLimit(1) }
            TagLabel(tags: tags).padding(.leading, 10)
            if note.driveOnly { Icon(name: "ic_cloud_download", size: 18, tint: Pal.muted).padding(.leading, 10) }
            if selection.on { PickMark(on: picked).padding(.leading, 12) }
        }
        .padding(.horizontal, 10)
        .frame(height: simple ? 44 : 78)
        .contentShape(Rectangle())
        .modifier(RowPlate(radius: 10, selected: picked))
        .overlay(alignment: .bottom) { Rectangle().fill(Pal.border).frame(height: 1).padding(.horizontal, 10).opacity(picked ? 0 : 0.6) }
        .onTapGesture(perform: open)
        .noteFrame(note.id)
        .contextMenu { NoteContextMenu(note: note, trash: trash) }
        .draggedNotes(note, enabled: !trash)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
        .accessibilityAddTraits(picked ? .isSelected : [])
        .accessibilityAction { open() }
        .accessibilityLabel("\(note.name), \(detail)" + (note.driveOnly ? uiText("library.on_drive_only") : ""))
        .task(id: note.id + note.drawnStamp + (simple ? "s" : "l") + (note.driveOnly ? "d" : "") + (dark ? "/dark" : "")) {
            if !simple { thumbnail = await Thumbnails.shared.image(note, width: 64, dark: dark) }
        }
    }

    private var detail: String {
        var parts = [LibraryQuery.detail(note, hit: hit)]
        if hit != nil { parts.append(uiText("library.page_count", Int64(note.pages))) }
        if showFolder && !note.folder.isEmpty { parts.append(FolderPath.label(note.folder)) }
        return parts.joined(separator: " / ")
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
            Button(many ? uiText("library.restore_notes", Int64(notes.count)) : uiText("library.sel_restore")) { flows?.restore(notes) { selection.end() } }
            Button(many ? uiText("library.permanently_delete_notes.library", Int64(notes.count)) : uiText("library.sel_purge"), role: .destructive) { flows?.purge(notes) { selection.end() } }
        } else {
            Button(many ? uiText("library.move_notes", Int64(notes.count)) : uiText("library.sel_move")) { flows?.move(notes) { selection.end() } }
            let allFavorite = notes.allSatisfy { favorites.contains($0.id) }
            Button(allFavorite ? uiText("library.sel_unfav") : uiText("library.sel_fav")) {
                for n in notes where favorites.contains(n.id) == allFavorite { favorites.toggle(n.id) }
            }
            Button(many ? uiText("노트 %@개에 태그", "\(notes.count)") : uiText("태그")) {
                NoteTagsView.show(notes: notes, model: model, overlays: overlays)
            }
            if !many {
                Button(uiText("새 창에서 열기")) {
                    DriveOnlyFlow(model: model, overlays: overlays).withContent(note) { openWindow(id: "main", value: $0.id) }
                }
                Divider()
                Button(uiText("c.rename")) { flows?.rename(note) }
            }
            Button(many ? uiText("PDF로 저장") : uiText("library.save_pdf")) { flows?.savePDFs(notes) { selection.end() } }
            if case .connected = model.link {
                Divider()
                DriveMarkToggle(notes: notes)
            }
            Divider()
            Button(many ? uiText("library.delete_notes", Int64(notes.count)) : uiText("pm.delete"), role: .destructive) { flows?.trash(notes) { selection.end() } }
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
            Circle().fill(on ? Pal.accent : Pal.paper.opacity(0.85))
            Circle().strokeBorder(on ? Pal.accent : Pal.quiet, lineWidth: 1.5)
            if on { Icon(name: "ic_check", size: 14, tint: Pal.bg) }
        }
        .frame(width: 22, height: 22)
        .accessibilityLabel(on ? uiText("library.selected") : uiText("library.not_selected"))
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
            .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Pal.accent, lineWidth: 2).opacity(over ? 1 : 0))
            .dropDestination(for: String.self) { items, _ in
                let ids = Set(items.flatMap { item -> [String] in
                    guard item.hasPrefix("penlens-notes:") else { return [] }
                    return item.dropFirst("penlens-notes:".count).split(separator: "\n").map(String.init)
                })
                let notes = model.notes.filter { ids.contains($0.id) && $0.folder != folder }
                guard !notes.isEmpty, let flows else { return false }
                flows.moveInto(notes, folder: folder) { selection.end() }
                return true
            } isTargeted: { over = $0 }
    }
}

struct FolderRows: View {
    @Environment(AppModel.self) private var model
    let folders: [String]
    let counts: [String: Int]
    let width: CGFloat
    let pick: (String) -> Void

    var body: some View {
        let gap: CGFloat = 12
        let columns = max(1, Int((width + gap) / (188 + gap)))
        let cell = floor((width - gap * CGFloat(columns - 1)) / CGFloat(columns))
        let rows = stride(from: 0, to: folders.count, by: columns).map { Array(folders[$0..<min($0 + columns, folders.count)]) }
        VStack(alignment: .leading, spacing: gap) {
            ForEach(rows.map { (key: "folders:" + $0[0], names: $0) }, id: \.key) { item in
                HStack(spacing: gap) {
                    ForEach(item.names, id: \.self) { name in
                        Button { pick(name) } label: { row(name).frame(width: cell) }
                            .buttonStyle(PressStyle(radius: 10))
                            .contextMenu { FolderMenu(path: name) }
                            .dropNotes(into: name)
                            .accessibilityLabel(uiText("library.folder_with_notes", "\(FolderPath.name(name))", Int64(counts[name] ?? 0))
                                                + (model.driveMarks.folders.contains(name) ? ", " + uiText("drive.mark") : ""))
                    }
                    Spacer(minLength: 0)
                }
            }
        }
    }

    private func row(_ name: String) -> some View {
        HStack(spacing: 10) {
            Icon(name: "ic_folder", size: 20, tint: Pal.muted)
            Text(FolderPath.name(name)).font(.system(size: 13, weight: .medium)).foregroundStyle(Pal.ink).lineLimit(1).truncationMode(.middle)
            Spacer(minLength: 4)
            if model.driveMarks.folders.contains(name) { Icon(name: "ic_cloud", size: 14, tint: Pal.quiet) }
            CountPill(count: counts[name] ?? 0)
        }
        .padding(.horizontal, 12)
        .frame(height: 44)
        .background(RoundedRectangle(cornerRadius: 10).fill(Pal.paper))
        .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(Pal.border, lineWidth: 1))
        .contentShape(RoundedRectangle(cornerRadius: 10))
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
