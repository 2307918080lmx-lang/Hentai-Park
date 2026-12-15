import ParkCore
import SwiftUI

private extension View {
    @ViewBuilder func shelfSheetSize() -> some View {
        #if os(macOS)
        self.frame(minWidth: 480, minHeight: 300)
        #else
        self
        #endif
    }
}

@MainActor struct ShelfCategoryManager: View {
    let session: ProgressSession
    let tr: (String) -> String
    let back: () -> Void
    @State private var rows: [LibraryCategory]?
    @State private var revision = 0
    @State private var editing = false
    @State private var deleting = false
    @State private var target: LibraryCategory?
    @State private var draft = ""
    @State private var message: String?
    @State private var busy = false

    var body: some View {
        VStack(alignment: .leading) {
            HStack {
                Button(tr("返回"), action: back)
                Text(tr("管理分类")).font(.headline)
                Spacer()
                Button(tr("新建分类")) { edit(nil) }.disabled(rows == nil)
            }.padding()
            if let message { Text(tr(message)).padding(.horizontal) }
            if let rows {
                if rows.isEmpty {
                    Text(tr("还没有分类")).padding()
                    Text(tr("分类用于整理收藏和下载；一部作品可以同时属于多个分类")).padding(.horizontal)
                }
                List {
                    ForEach(rows, id: \.id) { row in
                        HStack {
                            VStack(alignment: .leading) {
                                Text(row.name)
                                Text(tr("{value0} 部作品").replacingOccurrences(of: "{value0}", with: String(row.count))).font(.caption)
                            }
                            Spacer()
                            Menu {
                                Button(tr("重命名")) { edit(row) }
                                Button(tr("上移")) { move(row.id, by: -1) }.disabled(row.id == rows.first?.id)
                                Button(tr("下移")) { move(row.id, by: 1) }.disabled(row.id == rows.last?.id)
                                Button(tr("删除"), role: .destructive) { target = row; deleting = true }
                            } label: { Image(systemName: "ellipsis.circle") }
                            .accessibilityLabel(tr("更多") + " · " + row.name)
                            .accessibilityIdentifier("category-menu-\(row.id)-\(row.name)")
                        }
                    }
                }
            } else if message == nil { ProgressView() }
            else { Button(tr("重试")) { revision += 1 } }
        }
        .disabled(busy)
        .task(id: revision) {
            do {
                let fresh = try await session.shelfCategories()
                try Task.checkCancellation()
                rows = fresh
            } catch { if !Task.isCancelled { message = "加载失败"; rows = nil } }
        }
        .onReceive(NotificationCenter.default.publisher(for: .parkFavoritesChanged)) { _ in revision += 1 }
        .sheet(isPresented: $editing) {
            VStack(alignment: .leading, spacing: 16) {
                Text(tr(target == nil ? "新建分类" : "重命名分类")).font(.headline)
                TextField(tr("分类"), text: $draft).textFieldStyle(.roundedBorder).onSubmit(save)
                HStack {
                    Button(tr("取消"), role: .cancel) { editing = false }
                    Button(tr("确定"), action: save).keyboardShortcut(.defaultAction)
                }
            }.padding()
        }
        .alert(tr("删除分类「{value0}」？").replacingOccurrences(of: "{value0}", with: target?.name ?? ""), isPresented: $deleting) {
            Button(tr("取消"), role: .cancel) {}
            Button(tr("删除"), role: .destructive) {
                if let id = target?.id { write { try await session.removeShelfCategory(id) } }
            }
        } message: { Text(tr("分类中的作品不会被取消收藏；不再属于任何分类的作品会出现在\"默认\"中。")) }
    }

    private func edit(_ row: LibraryCategory?) {
        target = row; draft = row?.name ?? ""; message = nil; editing = true
    }

    private func save() {
        let name = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        let id = target?.id
        editing = false
        if !name.isEmpty { write(conflict: "分类名称为空或已存在") { try await session.nameShelfCategory(name, id: id) } }
    }

    private func move(_ id: Int64, by step: Int) {
        guard var order = rows?.map(\.id), let from = order.firstIndex(of: id), order.indices.contains(from + step) else { return }
        order.swapAt(from, from + step)
        write { try await session.reorderShelfCategories(order) }
    }

    private func write(conflict: String = "保存失败，请重试", _ change: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        busy = true; message = nil
        Task {
            defer { busy = false }
            do { try await change() }
            catch StorageError.Conflict { message = conflict; revision += 1 }
            catch { message = "保存失败，请重试" }
        }
    }
}

@MainActor private struct ShelfMigration: View {
    let work: LibraryWork
    let session: ProgressSession
    let incognito: Bool
    let tr: (String) -> String
    let cancel: () -> Void
    let completed: (String) -> Void
    @StateObject private var prompt = SitePrompt()
    @State private var sites: [InstalledSite]?
    @State private var site: InstalledSite?
    @State private var results: [SiteWork]?
    @State private var choice: SiteWork?
    @State private var term = ""
    @State private var categories = true
    @State private var progress = true
    @State private var busy = false
    @State private var failed = false
    @State private var request = 0

    var body: some View {
        VStack(alignment: .leading) {
            Text(tr("迁移到其他站点")).font(.headline)
            Text(work.title)
            if let site, let choice {
                Text(site.name ?? site.key)
                Text(choice.title)
                Toggle(tr("复制分类"), isOn: $categories)
                if work.media != "game" {
                    Toggle(tr("复制已读章节"), isOn: $progress).disabled(incognito)
                }
                HStack {
                    Button(tr("复制")) { apply(site, choice, remove: false) }
                    Button(tr("迁移")) { apply(site, choice, remove: true) }
                }
                Button(tr("返回")) { self.choice = nil; failed = false }
            } else if let site {
                Text(site.name ?? site.key)
                TextField(tr("搜索"), text: $term)
                Button(tr("搜索")) { request += 1 }.disabled(term.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                if let results {
                    if results.isEmpty { Text(tr("没有找到")) }
                    List(results) { row in Button(row.title) { choice = row; failed = false } }
                }
                Button(tr("返回")) { self.site = nil; results = nil; failed = false }
            } else if let sites {
                if sites.isEmpty { Text(tr("没有找到")) }
                List(sites) { target in Button(target.name ?? target.key) {
                    site = target; term = work.title; request += 1
                } }
            }
            if busy { ProgressView() }
            if failed {
                Text(tr("加载失败"))
                if choice == nil { Button(tr("重试")) { request += 1 } }
            }
            Button(tr("取消"), action: cancel)
        }
        .padding().shelfSheetSize().disabled(busy).interactiveDismissDisabled(busy)
        .siteConfirmation(prompt, tr: tr)
        .task(id: request) {
            busy = true; failed = false
            defer { if !Task.isCancelled { busy = false } }
            do {
                guard let library = InstalledSources.library else { throw SiteReadError.malformed }
                if let site {
                    results = nil
                    let page = try await prompt.perform { confirmation in
                        try await session.sitePage(library, site: site, keyword: term.trimmingCharacters(in: .whitespacesAndNewlines),
                            page: 1, cursor: nil, confirmation: confirmation)
                    }
                    try Task.checkCancellation()
                    results = page.items
                } else {
                    sites = try await session.sites(library).filter {
                        $0.key != work.source && $0.mediaType == work.media && $0.search == true && $0.detail
                    }
                }
            } catch { if !Task.isCancelled { failed = true } }
        }.onAppear { progress = !incognito && work.media != "game" }
    }

    private func apply(_ site: InstalledSite, _ choice: SiteWork, remove: Bool) {
        guard !busy, let library = InstalledSources.library else { return }
        busy = true; failed = false
        Task {
            defer { busy = false }
            do {
                let detail = try await prompt.perform { confirmation in
                    try await session.siteDetail(library, site: site.key, id: choice.id,
                        preview: choice, confirmation: confirmation)
                }
                let removed = try await session.migrateFavorite(from: work, to: site, item: detail,
                    categories: categories, progress: progress && !incognito && work.media != "game", remove: remove)
                if removed {
                    completed(tr("已迁移到 {value0}").replacingOccurrences(of: "{value0}", with: site.name ?? site.key))
                } else {
                    completed(tr(remove ? "已复制到新的站点；未匹配的进度保留在原收藏中" : "已复制到新的站点"))
                }
            } catch { failed = true }
        }
    }
}

@MainActor private struct ShelfMigrationBatch: View {
    let works: [LibraryWork]
    let session: ProgressSession
    let incognito: Bool
    let tr: (String) -> String
    let cancel: () -> Void
    let completed: (String, Bool) -> Void
    @State private var index = 0

    var body: some View {
        let work = works[index]
        ShelfMigration(work: work, session: session, incognito: incognito, tr: tr,
            cancel: cancel, completed: { message in
                let finished = index + 1 == works.count
                if !finished { index += 1 }
                completed(message, finished)
            }).id(work.libraryID)
    }
}

@MainActor final class ShelfOptions: ObservableObject {
    @Published var term = ""
    @Published var category: Int64?
    @Published var grid = true
    @Published var display = ShelfPreferences()
    @Published var stats: [String: FavoriteCardInfo] = [:]
    @Published var categories: [LibraryCategory] = []
    @Published var selected = Set<LibraryWorkID>()
    @Published var selecting = false
    @Published var failed = false

    func refresh(_ session: ProgressSession) async {
        do {
            let info = try await session.favoriteStats()
            let groups = try await session.shelfCategories()
            let prefs = try await session.shelfPreferences()
            let layout = try await session.shelfGrid()
            try Task.checkCancellation()
            stats = info
            categories = groups
            display = prefs
            grid = layout
            failed = false
        } catch { if !Task.isCancelled { failed = true } }
    }

    func rows(_ works: [LibraryWork]) -> [LibraryWork] {
        let sort = display.librarySort, ascending = display.librarySortAsc
        let sources = Set(display.libraryFilterSources)
        let categoryName = categories.first { $0.id == category }?.name
        func info(_ work: LibraryWork) -> FavoriteCardInfo? { stats[work.source + ":" + work.workId] }
        func rank(_ work: LibraryWork) -> Int64 {
            switch sort {
            case "read": return work.historyMs ?? 0
            case "updated": return info(work)?.updated ?? 0
            default: return info(work)?.added ?? 0
            }
        }
        return works.filter { work in
            work.favorite && (term.isEmpty || work.title.localizedCaseInsensitiveContains(term)) &&
                (category == nil || categoryName.map(work.categoryNames.contains) == true) &&
                (display.libraryFilterKind == "all" || work.media == display.libraryFilterKind) &&
                (sources.isEmpty || sources.contains(work.source)) &&
                (!display.libraryFilterUnread || (info(work)?.unread ?? 0) > 0) &&
                (!display.libraryFilterDownloaded || info(work)?.downloaded == true)
        }.sorted { a, b in
            let titles = a.title.localizedStandardCompare(b.title)
            if sort == "title", titles != .orderedSame { return ascending ? titles == .orderedAscending : titles == .orderedDescending }
            if sort != "title", rank(a) != rank(b) { return ascending ? rank(a) < rank(b) : rank(a) > rank(b) }
            if titles != .orderedSame { return titles == .orderedAscending }
            return (a.source, a.workId) < (b.source, b.workId)
        }
    }

    func setSelected(_ id: LibraryWorkID, to value: Bool) {
        selecting = true
        if value { selected.insert(id) } else { selected.remove(id) }
    }

    func finishSelection() {
        selecting = false
        selected.removeAll()
    }
}

@MainActor struct ShelfWorkGrid: View {
    @ObservedObject var options: ShelfOptions
    let works: [LibraryWork]
    let session: ProgressSession
    let tr: (String) -> String
    let details: (LibraryWork) -> Void
    let open: (LibraryWork, String) -> Void
    var containerWidth: CGFloat = 390
    @State private var expanded: LibraryWorkID?
    @Environment(\.colorScheme) private var scheme
    @Environment(\.sizeCategory) private var textSize

    var body: some View {
        let textOnly = works.allSatisfy { $0.media == "novel" && (options.stats[$0.source + ":" + $0.workId]?.cover ?? "").isEmpty }
        let columns = textOnly
            ? [GridItem(.flexible())]
            : ParkAspect.gridColumns(
                for: containerWidth,
                aspect: ParkAspect.portrait,
                accessibility: textSize.isAccessibilityCategory,
                fixed: options.display.gridColumns
            )
        if options.grid {
            LazyVGrid(columns: columns, alignment: .leading, spacing: ParkGap.l) { entries }
                .padding(.horizontal, ParkGap.page)
        } else {
            LazyVStack(alignment: .leading, spacing: 0) { entries }
                .padding(.horizontal, ParkGap.page)
        }
    }

    private var entries: some View {
        ForEach(works, id: \.libraryID) { work in
            let info = options.stats[work.source + ":" + work.workId]
            let selected = options.selected.contains(work.libraryID)
            let localOnly = work.source == "local" || work.media == "bundle"
            let canOpenLocal = work.downloaded && !work.invalidDownload && !work.chapters.isEmpty
            let placeholder = ParkAspect.placeholderSymbol(mediaType: work.media, category: work.contentDomain)
            VStack(alignment: .leading, spacing: 6) {
                Button {
                    if options.selecting {
                        ParkHaptics.selection()
                        options.setSelected(work.libraryID, to: !selected)
                    } else if localOnly {
                        expanded = expanded == work.libraryID ? nil : work.libraryID
                    } else {
                        details(work)
                    }
                } label: {
                    if options.grid {
                        VStack(alignment: .leading, spacing: 6) {
                            ZStack(alignment: .topLeading) {
                                ParkCoverImage(
                                    session: session,
                                    source: work.source,
                                    address: info?.cover ?? "",
                                    aspect: ParkAspect.portrait,
                                    placeholder: placeholder
                                )
                                if options.selecting {
                                    Image(systemName: selected ? "checkmark.circle.fill" : "circle")
                                        .font(.title3)
                                        .foregroundColor(selected ? .accentColor : .white)
                                        .padding(6)
                                        .background(Circle().fill(ParkPalette.scrim))
                                        .padding(6)
                                }
                                if options.display.badgeUnread, let info, !info.oneShot, info.unread > 0 {
                                    HStack {
                                        Spacer()
                                        Text(String(info.unread))
                                            .font(.caption2.weight(.semibold).monospacedDigit())
                                            .foregroundColor(.white)
                                            .padding(.horizontal, 6)
                                            .padding(.vertical, 2)
                                            .background(Capsule().fill(Color.accentColor))
                                            .padding(6)
                                    }
                                }
                            }
                            Text(work.title)
                                .font(.system(.subheadline, design: .serif).weight(.medium))
                                .foregroundColor(ParkPalette.onSurface(scheme))
                                .lineLimit(2)
                                .multilineTextAlignment(.leading)
                                .frame(maxWidth: .infinity, minHeight: 36, alignment: .topLeading)
                            HStack(spacing: 4) {
                                if options.display.badgeSource {
                                    Text(work.source)
                                        .font(.caption2)
                                        .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                                        .lineLimit(1)
                                }
                                if options.display.badgeDownloaded, info?.downloaded == true {
                                    Image(systemName: "arrow.down.circle.fill")
                                        .font(.caption2)
                                        .foregroundColor(.accentColor)
                                }
                            }
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .contentShape(Rectangle())
                    } else {
                        HStack(alignment: .center, spacing: ParkGap.m) {
                            if options.selecting {
                                Image(systemName: selected ? "checkmark.circle.fill" : "circle")
                                    .foregroundColor(selected ? .accentColor : ParkPalette.onSurfaceVariant(scheme))
                            }
                            ParkCoverImage(
                                session: session,
                                source: work.source,
                                address: info?.cover ?? "",
                                aspect: ParkAspect.portrait,
                                placeholder: placeholder,
                                maxDecodeSize: 240,
                                cornerRadius: 8
                            )
                            .frame(width: 46, height: 64)
                            VStack(alignment: .leading, spacing: 4) {
                                Text(work.title)
                                    .font(.system(.body, design: .serif).weight(.medium))
                                    .foregroundColor(ParkPalette.onSurface(scheme))
                                    .lineLimit(2)
                                    .multilineTextAlignment(.leading)
                                HStack(spacing: 6) {
                                    if options.display.badgeSource {
                                        Text(work.source)
                                            .font(.caption)
                                            .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                                    }
                                    if !work.categoryNames.isEmpty {
                                        Text(work.categoryNames.prefix(2).joined(separator: " · "))
                                            .font(.caption)
                                            .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                                            .lineLimit(1)
                                    }
                                    if options.display.badgeDownloaded, info?.downloaded == true {
                                        Text(tr("已下载"))
                                            .font(.caption2.weight(.medium))
                                            .foregroundColor(.accentColor)
                                            .padding(.horizontal, 6)
                                            .padding(.vertical, 2)
                                            .background(Capsule().fill(Color.accentColor.opacity(0.14)))
                                    }
                                }
                            }
                            Spacer(minLength: 0)
                            if options.display.badgeUnread, let info, !info.oneShot, info.unread > 0 {
                                Text(String(info.unread))
                                    .font(.caption.weight(.semibold).monospacedDigit())
                                    .foregroundColor(.white)
                                    .padding(.horizontal, 7)
                                    .padding(.vertical, 3)
                                    .background(Capsule().fill(Color.accentColor))
                            }
                        }
                        .padding(.vertical, 8)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .contentShape(Rectangle())
                    }
                }
                .buttonStyle(.plain)
                .accessibilityLabel(Text(work.title))
                .accessibilityAddTraits(selected ? [.isSelected] : [])
                .disabled(!options.selecting && localOnly && !canOpenLocal)

                if !options.selecting, canOpenLocal {
                    if !localOnly {
                        Button(tr(expanded == work.libraryID ? "收起" : "下载的章节")) {
                            expanded = expanded == work.libraryID ? nil : work.libraryID
                        }
                        .font(.caption)
                        .foregroundColor(.accentColor)
                        .buttonStyle(.plain)
                    }
                    if expanded == work.libraryID {
                        VStack(alignment: .leading, spacing: 4) {
                            ForEach(work.chapters, id: \.id) { chapter in
                                Button(chapter.title) { open(work, chapter.id) }
                                    .font(.footnote)
                                    .foregroundColor(ParkPalette.onSurface(scheme))
                                    .buttonStyle(.plain)
                                    .padding(.vertical, 3)
                            }
                        }
                        .padding(.leading, options.grid ? 0 : 58)
                    }
                }
                if !options.grid {
                    Divider().background(ParkPalette.outlineVariant(scheme))
                }
            }
            .accessibilityElement(children: .contain)
            .contextMenu {
                Toggle(isOn: Binding(get: { options.selected.contains(work.libraryID) },
                                     set: { options.setSelected(work.libraryID, to: $0) })) {
                    Label(work.title, systemImage: "checkmark.circle")
                }
            }
            .accessibilityAction(named: Text(tr("批量选择") + " · " + work.title)) {
                options.setSelected(work.libraryID, to: !options.selected.contains(work.libraryID))
            }
        }
    }
}

enum DownloadTileAction: Equatable {
    case resume(String), details, unavailable
    static func resolve(grid: Bool, cover: Bool, canShowDetail: Bool, canRead: Bool,
                        saved: String?, chapters: [String]) -> Self {
        if grid == cover {
            guard canRead, let first = chapters.first else { return .unavailable }
            if let saved, chapters.contains(saved) { return .resume(saved) }
            return .resume(first)
        }
        return canShowDetail ? .details : .unavailable
    }
}

@MainActor struct DownloadArtwork: View {
    let session: ProgressSession
    let work: LibraryWork
    let allowRemote: Bool
    var aspect: CGFloat = ParkAspect.portrait
    @Environment(\.blurCovers) private var globalBlur
    @Environment(\.colorScheme) private var scheme
    @State private var descriptor: (String, Bool)?
    @State private var offlinePixels: CGImage?

    private var placeholder: String {
        ParkAspect.placeholderSymbol(mediaType: work.media, category: work.contentDomain)
    }

    var body: some View {
        Group {
            if let offlinePixels {
                Color.clear
                    .aspectRatio(aspect, contentMode: .fit)
                    .overlay {
                        ZStack {
                            ParkPalette.surfaceHigh(scheme)
                            Image(decorative: offlinePixels, scale: 1)
                                .resizable()
                                .aspectRatio(contentMode: .fit)
                                .blur(radius: globalBlur ? 14 : 0)
                        }
                    }
                    .clipShape(RoundedRectangle(cornerRadius: ParkRadii.small, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: ParkRadii.small, style: .continuous)
                            .stroke(ParkPalette.outlineVariant(scheme), lineWidth: 0.5)
                    )
            } else if allowRemote, let descriptor {
                ParkCoverImage(
                    session: session,
                    source: work.source,
                    address: descriptor.0,
                    aspect: aspect,
                    placeholder: placeholder,
                    coverBlurred: descriptor.1,
                    maxDecodeSize: 360
                )
            } else {
                ParkCoverImage(
                    session: session,
                    source: work.source,
                    address: "",
                    aspect: aspect,
                    placeholder: placeholder
                )
            }
        }
        .accessibilityHidden(true)
        .task(id: "\(work.source)|\(work.workId)|\(allowRemote)|\(work.chapters.count)") {
            descriptor = nil
            offlinePixels = nil
            if work.downloaded && !work.invalidDownload && work.media == "comic" {
                if let asset = try? await session.offlineCoverAsset(work),
                   let decoded = try? await decodedPage(asset, maxSize: 360) {
                    if !Task.isCancelled {
                        offlinePixels = decoded
                        return
                    }
                }
            }
            guard allowRemote else { return }
            do {
                let value = try await session.downloadCoverDescriptor(work)
                try Task.checkCancellation()
                descriptor = value
            } catch { }
        }
    }
}

@MainActor struct DownloadSelectionGesture: ViewModifier {
    let grid: Bool
    let work: LibraryWork
    @ObservedObject var selection: DownloadSelection
    let tr: (String) -> String

    @ViewBuilder func body(content: Content) -> some View {
        if grid, !selection.selecting {
            content.simultaneousGesture(LongPressGesture().onEnded { _ in select() })
                .accessibilityAction(named: Text(tr("批量选择"))) { select() }
        } else {
            content.modifier(DownloadRowSelectionMenu(enabled: !grid, work: work, selection: selection, tr: tr))
        }
    }

    private func select() {
        guard !selection.selecting else { return }
        ParkHaptics.selection()
        selection.selected = [work.libraryID]
        selection.selecting = true
    }
}

@MainActor struct ShelfCover: View {
    let session: ProgressSession
    let source: String
    let address: String
    var placeholder = "book"
    var aspect: CGFloat = ParkAspect.portrait

    var body: some View {
        ParkCoverImage(
            session: session,
            source: source,
            address: address,
            aspect: aspect,
            placeholder: placeholder
        )
    }
}

@MainActor struct ShelfControls: View {
    private enum Panel: Identifiable {
        case filters, categories
        case migration([LibraryWork])
        var id: String {
            switch self {
            case .filters: return "filters"
            case .categories: return "categories"
            case .migration: return "migration"
            }
        }
    }
    @ObservedObject var options: ShelfOptions
    let session: ProgressSession
    let visible: [LibraryWork]
    let sources: [String]
    let incognito: Bool
    let tr: (String) -> String
    let manageCategories: () -> Void
    var openUpdates: (() -> Void)? = nil
    var openPlaylists: (() -> Void)? = nil
    var openSubscriptions: (() -> Void)? = nil
    var locale: String = "en"
    @Environment(\.colorScheme) private var scheme
    @State private var panel: Panel?
    @State private var draft = ShelfPreferences()
    @State private var searchDraft = ""
    @State private var categoryDraft: Int64?
    @State private var removing = false
    @State private var working = false
    @State private var failed = false
    @State private var name = ""
    @State private var outcome = ""

    private var targets: [LibraryWork] { visible.filter { options.selected.contains($0.libraryID) } }
    private var hasActiveFilters: Bool {
        options.display.libraryFilterKind != "all"
            || !options.display.libraryFilterSources.isEmpty
            || options.display.libraryFilterUnread
            || options.display.libraryFilterDownloaded
    }

    var body: some View {
        VStack(alignment: .leading, spacing: ParkGap.s) {
            if options.failed {
                HStack {
                    Text(tr("加载失败")).font(.footnote).foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                    Spacer()
                    Button(tr("重试")) { Task { await options.refresh(session) } }
                }
                .padding(.horizontal, ParkGap.page)
            }
            if options.selecting {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: ParkGap.s) {
                        ParkFilterPill(label: tr("取消选择"), selected: false, icon: "xmark") {
                            options.finishSelection()
                        }
                        ParkFilterPill(label: tr("分类"), selected: false, icon: "folder") {
                            name = ""; panel = .categories
                        }
                        .disabled(targets.isEmpty)
                        ParkFilterPill(label: tr("迁移到其他站点"), selected: false, icon: "arrow.right.arrow.left") {
                            let selection = targets
                            if !selection.isEmpty { panel = .migration(selection) }
                        }
                        .disabled(targets.isEmpty)
                        ParkFilterPill(label: tr("标为已读"), selected: false, icon: "checkmark.circle") {
                            apply(.markRead)
                        }
                        .disabled(targets.isEmpty)
                        Button {
                            removing = true
                        } label: {
                            HStack(spacing: 4) {
                                Image(systemName: "trash").font(.caption)
                                Text(tr("取消收藏")).font(.subheadline.weight(.medium))
                            }
                            .foregroundColor(.red)
                            .padding(.horizontal, 12)
                            .frame(minHeight: 34)
                            .background(Capsule().fill(Color.red.opacity(0.14)))
                        }
                        .buttonStyle(.plain)
                        .disabled(targets.isEmpty)
                    }
                    .padding(.horizontal, ParkGap.page)
                }
            } else {
                HStack(spacing: ParkGap.s) {
                    HStack(spacing: 6) {
                        Image(systemName: "magnifyingglass")
                            .font(.footnote)
                            .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                        TextField(tr("搜索"), text: $options.term)
                            .textFieldStyle(.plain)
                            .accessibilityIdentifier("shelf-search")
                        if !options.term.isEmpty {
                            Button {
                                options.term = ""
                            } label: {
                                Image(systemName: "xmark.circle.fill")
                                    .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel(tr("清空"))
                        }
                    }
                    .padding(.horizontal, 12)
                    .frame(minHeight: 36)
                    .background(Capsule().fill(ParkPalette.surfaceHigh(scheme)))

                    Button {
                        let next = !options.grid
                        ParkHaptics.selection()
                        working = true
                        Task {
                            defer { working = false }
                            do { try await session.setShelfGrid(next); options.grid = next; failed = false }
                            catch { failed = true }
                        }
                    } label: {
                        Image(systemName: options.grid ? "list.bullet" : "square.grid.2x2")
                            .font(.subheadline)
                            .foregroundColor(ParkPalette.onSurface(scheme))
                            .frame(width: 36, height: 36)
                            .background(Circle().fill(ParkPalette.surfaceHigh(scheme)))
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(tr(options.grid ? "切换为列表" : "切换为网格"))

                    Button {
                        draft = options.display; searchDraft = options.term; categoryDraft = options.category
                        failed = false; panel = .filters
                    } label: {
                        Image(systemName: hasActiveFilters ? "line.3.horizontal.decrease.circle.fill" : "line.3.horizontal.decrease.circle")
                            .font(.subheadline)
                            .foregroundColor(hasActiveFilters ? .accentColor : ParkPalette.onSurface(scheme))
                            .frame(width: 36, height: 36)
                            .background(Circle().fill(hasActiveFilters ? Color.accentColor.opacity(0.15) : ParkPalette.surfaceHigh(scheme)))
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(tr("筛选与排序"))

                    Menu {
                        Button { options.selecting = true } label: {
                            Label(tr("批量选择"), systemImage: "checkmark.circle")
                        }
                        Button { manageCategories() } label: {
                            Label(tr("管理分类"), systemImage: "folder.badge.gearshape")
                        }
                        if let openUpdates {
                            Button { openUpdates() } label: {
                                Label(tr("书库更新"), systemImage: "arrow.triangle.2.circlepath")
                            }
                        }
                        if let openPlaylists {
                            Button { openPlaylists() } label: {
                                Label(tr("播放列表"), systemImage: "play.square.stack")
                            }
                            .accessibilityIdentifier("saved-author-playlists")
                        }
                        if let openSubscriptions {
                            Button { openSubscriptions() } label: {
                                Label(tr("订阅更新"), systemImage: "bell")
                            }
                        }
                    } label: {
                        Image(systemName: "ellipsis.circle")
                            .font(.subheadline)
                            .foregroundColor(ParkPalette.onSurface(scheme))
                            .frame(width: 36, height: 36)
                            .background(Circle().fill(ParkPalette.surfaceHigh(scheme)))
                    }
                    .accessibilityLabel(tr("更多"))
                }
                .padding(.horizontal, ParkGap.page)

                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: ParkGap.s) {
                        ParkFilterPill(label: tr("全部分类"), selected: options.category == nil) {
                            options.category = nil
                        }
                        ForEach(options.categories, id: \.id) { cat in
                            ParkFilterPill(label: cat.name, selected: options.category == cat.id) {
                                options.category = cat.id
                            }
                        }
                        if let library = InstalledSources.library {
                            SiteFavoritesEntry(session: session, library: library, locale: locale,
                                               incognito: incognito, tr: tr)
                        }
                        if let openUpdates {
                            ParkFilterPill(label: tr("书库更新"), selected: false, icon: "sparkles") {
                                openUpdates()
                            }
                        }
                    }
                    .padding(.horizontal, ParkGap.page)
                }
            }
            if failed {
                Text(tr("保存失败，请重试"))
                    .font(.caption)
                    .foregroundColor(.red)
                    .padding(.horizontal, ParkGap.page)
            }
            if !outcome.isEmpty {
                Text(outcome)
                    .font(.caption)
                    .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                    .padding(.horizontal, ParkGap.page)
            }
        }
        .disabled(working)
        .sheet(item: $panel) { sheet in
            switch sheet {
            case .filters: filterPanel
            case .categories: categoryPanel
            case .migration(let works):
                ShelfMigrationBatch(works: works, session: session, incognito: incognito, tr: tr,
                    cancel: { panel = nil }, completed: { message, finished in
                        outcome = message
                        if finished { options.finishSelection(); panel = nil }
                    })
            }
        }
        .alert(tr("取消收藏 {value0} 部作品？").replacingOccurrences(of: "{value0}", with: String(targets.count)),
               isPresented: $removing) {
            Button(tr("取消"), role: .cancel) {}
            Button(tr("取消收藏"), role: .destructive) { apply(.remove) }
        }
    }

    private var filterPanel: some View {
        VStack {
            Form {
                TextField(tr("搜索"), text: $searchDraft)
                Picker(tr("分类"), selection: $categoryDraft) {
                    Text(tr("全部分类")).tag(nil as Int64?)
                    ForEach(options.categories, id: \.id) { Text($0.name).tag(Optional($0.id)) }
                }.pickerStyle(.menu).accessibilityIdentifier("shelf-category")
                Picker(tr("媒体类型"), selection: $draft.libraryFilterKind) {
                    ForEach(["all","comic","novel","video","voice","game","article"], id: \.self) { key in
                        Text(tr(["all":"全部","comic":"漫画","novel":"小说","video":"视频","voice":"音声","game":"游戏","article":"文章"][key] ?? key)).tag(key)
                    }
                }
                Section(header: Text(tr("站点"))) {
                    ForEach(Array(Set(sources + draft.libraryFilterSources)).sorted(), id: \.self) { source in
                        Toggle(source, isOn: Binding(get: { draft.libraryFilterSources.contains(source) }, set: { selected in
                            draft.libraryFilterSources.removeAll { $0 == source }
                            if selected { draft.libraryFilterSources.append(source) }
                        }))
                    }
                }
                Toggle(tr("有未读"), isOn: $draft.libraryFilterUnread)
                Toggle(tr("已下载"), isOn: $draft.libraryFilterDownloaded)
                Picker(tr("排序"), selection: $draft.librarySort) {
                    ForEach(["added","title","read","updated"], id: \.self) { key in
                        Text(tr(["added":"添加时间","title":"标题","read":"最近阅读","updated":"最近更新"][key] ?? "")).tag(key)
                    }
                }
                Toggle(tr("升序"), isOn: $draft.librarySortAsc)
                Picker(tr("每行封面数"), selection: $draft.gridColumns) {
                    Text(tr("自动")).tag(0)
                    ForEach([2,3,4], id: \.self) { Text(String($0)).tag($0) }
                }
                Toggle(tr("站点图标"), isOn: $draft.badgeSource)
                Toggle(tr("未读数徽标"), isOn: $draft.badgeUnread)
                Toggle(tr("已下载徽标"), isOn: $draft.badgeDownloaded)
            }
            if failed { Text(tr("保存失败，请重试")) }
            HStack {
                Button(tr("取消")) { panel = nil }
                Button(tr("完成")) {
                    working = true
                    Task {
                        defer { working = false }
                        do {
                            try await session.saveShelfOptions(draft)
                            options.display = draft; options.term = searchDraft; options.category = categoryDraft
                            failed = false; panel = nil
                        } catch { failed = true }
                    }
                }
            }
        }.padding().shelfSheetSize().disabled(working).interactiveDismissDisabled()
    }
    private var categoryPanel: some View {
        VStack {
            List(options.categories, id: \.id) { row in
                Button(row.name) { apply(.addCategory(id: row.id)) }
            }
            TextField(tr("新建分类"), text: $name)
            Button(tr("新建分类")) {
                working = true
                Task {
                    defer { working = false }
                    do { try await session.nameShelfCategory(name); await options.refresh(session); name = ""; failed = false }
                    catch { failed = true }
                }
            }.disabled(name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            if failed { Text(tr("保存失败，请重试")) }
            Button(tr("取消")) { panel = nil }
        }.padding().shelfSheetSize().disabled(working)
    }

    private func apply(_ action: FavoriteEdit) {
        guard !working, !targets.isEmpty else { return }
        let selected = targets
        working = true
        Task {
            defer { working = false }
            do {
                try await session.editFavorites(selected, action: action)
                failed = false
                panel = nil
                options.finishSelection()
            } catch { failed = true }
        }
    }
}
