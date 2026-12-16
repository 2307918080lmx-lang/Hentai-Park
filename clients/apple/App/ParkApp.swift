import SwiftUI
import UniformTypeIdentifiers
import ParkCore
import ImageIO
import LocalAuthentication
#if os(iOS)
import UIKit
#else
import AppKit
#endif

private struct PrivacyObscuredKey: EnvironmentKey { static let defaultValue = false }
private struct CoverBlurKey: EnvironmentKey { static let defaultValue = false }
private struct DataSavingModeKey: EnvironmentKey { static let defaultValue = DataSavingMode.off }
#if os(iOS)
private struct WindowSceneIdentifierKey: EnvironmentKey { static let defaultValue: String? = nil }
private extension EnvironmentValues {
    var windowSceneIdentifier: String? {
        get { self[WindowSceneIdentifierKey.self] }
        set { self[WindowSceneIdentifierKey.self] = newValue }
    }
}
#endif
extension EnvironmentValues {
    var dataSavingMode: DataSavingMode {
        get { self[DataSavingModeKey.self] }
        set { self[DataSavingModeKey.self] = newValue }
    }
    var blurCovers: Bool {
        get { self[CoverBlurKey.self] }
        set { self[CoverBlurKey.self] = newValue }
    }
    var privacyObscured: Bool {
        get { self[PrivacyObscuredKey.self] }
        set { self[PrivacyObscuredKey.self] = newValue }
    }
}

@main
@MainActor
struct ParkApp: App {
    #if os(iOS)
    @UIApplicationDelegateAdaptor(ParkAppDelegate.self) private var delegate
    #else
    @NSApplicationDelegateAdaptor(DesktopActivation.self) private var desktop
    #endif
    @StateObject private var access = LibraryAccess()
    @StateObject private var downloads = DownloadQueue()
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            ProtectedWindow(access: access).environmentObject(downloads).environmentObject(downloads.recordings)
                .preferredColorScheme(access.colorScheme)
                .accentColor(access.privacy?.seedColor.map { Color(parkRGB: $0) })
            #if os(macOS)
                .environmentObject(desktop)
            #endif
        }
            .onChange(of: phase) { downloads.transition($0) }
            #if os(macOS)
            .onChange(of: desktop.active) { access.transition($0 ? .active : .inactive) }
            .commands { LibraryCommands(access: access) }
            #else
            .onChange(of: phase) { access.transition($0) }
            #endif
    }
}

#if os(macOS)
@MainActor private final class DesktopActivation: NSObject, NSApplicationDelegate, ObservableObject {
    @Published private(set) var active = false

    func applicationDidBecomeActive(_ notification: Notification) { active = true }
    func applicationWillResignActive(_ notification: Notification) { active = false }
}

@MainActor private struct DesktopWindowActivity: NSViewRepresentable {
    @Binding var main: Bool

    func makeNSView(context: Context) -> Monitor {
        let monitor = Monitor()
        monitor.changed = { main = $0 }
        return monitor
    }

    func updateNSView(_ view: Monitor, context: Context) {}

    final class Monitor: NSView {
        var changed: ((Bool) -> Void)?

        override func hitTest(_ point: NSPoint) -> NSView? { nil }

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            let center = NotificationCenter.default
            center.removeObserver(self)
            guard let window else { return }
            for name in [NSWindow.didBecomeMainNotification, NSWindow.didResignMainNotification] {
                center.addObserver(self, selector: #selector(updateActivity(_:)), name: name, object: window)
            }
            // 等 SwiftUI 安装好观察视图后同步初始状态，再以原生窗口通知更新。
            Task { @MainActor [weak self] in self?.updateActivity() }
        }

        @objc private func updateActivity(_ notification: Notification? = nil) {
            changed?(window?.isMainWindow == true)
        }
    }
}
#endif

@MainActor private final class LibraryAccess: ObservableObject {
    @Published private(set) var privacy: LibraryPrivacy?
    @Published private var protection = LibraryLockState()
    var locked: Bool { protection.locked }
    @Published private(set) var failed = false
    @Published private(set) var busy = false
    private var authentication: LAContext?
    private var copy = try? CopyCatalog(locale: Locale.preferredLanguages.first ?? "en", pluginJson: nil)
    func tr(_ key: String) -> String { copy?.text(key: key, params: [:]) ?? key }
    var locale: String { copy?.locale() ?? "en" }
    var colorScheme: ColorScheme? {
        switch privacy?.themeMode { case 1: return .light; case 2: return .dark; default: return nil }
    }

    func load(confirmAge: Bool = false, afterRestore: Bool = false) async {
        if afterRestore {
            // 同一进程的其他窗口可能正在保存设置；随后按恢复出的配置重新评估应用锁。
            while busy {
                do { try await Task.sleep(nanoseconds: 50_000_000) } catch { return }
            }
        }
        guard !busy, privacy == nil || confirmAge || afterRestore else { return }
        busy = true
        failed = false
        defer { busy = false }
        do {
            let session = try await ProgressSession.openApplicationLibrary()
            let settings: LibraryPrivacy
            do {
                if confirmAge { try await session.confirmAge() }
                settings = try await session.privacySettings()
            } catch { await session.close(); throw error }
            await session.close()
            try Task.checkCancellation()
            let language = settings.language.flatMap { $0.isEmpty || $0 == "system" ? nil : $0 }
            copy = try CopyCatalog(locale: language ?? Locale.preferredLanguages.first ?? "en", pluginJson: nil)
            protection.load(enabled: settings.appLock == true)
            privacy = settings
            await SubscriptionScheduler.shared.schedule(hours: settings.subscriptionHours)
        } catch {
            if !Task.isCancelled {
                if afterRestore { privacy = nil }
                failed = true
            }
        }
    }

    func transition(_ phase: ScenePhase) {
        if phase == .active {
            guard privacy?.appLock == true else { return }
            protection.resume(at: ProcessInfo.processInfo.systemUptime, grace: privacy?.appLockAfter ?? 0)
        } else {
            #if os(macOS)
            if phase == .inactive && authentication != nil { return }
            #else
            if phase != .background { return }
            #endif
            if privacy?.appLock == true { protection.leave(at: ProcessInfo.processInfo.systemUptime) }
            authentication?.invalidate()
            authentication = nil
        }
    }

    func setIncognito(_ enabled: Bool) async {
        guard privacy?.adultConfirmed == true, !locked, !busy else { return }
        busy = true
        failed = false
        defer { busy = false }
        do {
            let session = try await ProgressSession.openApplicationLibrary()
            do {
                try await session.setIncognito(enabled)
                privacy = try await session.privacySettings()
            } catch { await session.close(); throw error }
            await session.close()
        } catch { failed = true }
    }

    func updatePrivacy(_ name: String, enabled: Bool) async {
        guard !busy else { return }
        busy = true
        failed = false
        defer { busy = false }
        do {
            if name == "appLock", enabled, privacy?.appLock != true {
                guard try await authenticateOwner(reason: "验证身份以开启应用锁") else { failed = true; return }
            }
            let session = try await ProgressSession.openApplicationLibrary()
            do {
                try await session.setPrivacyPreference(name, enabled: enabled)
                privacy = try await session.privacySettings()
            } catch { await session.close(); throw error }
            await session.close()
        } catch let error as LAError where [.userCancel, .systemCancel, .appCancel].contains(error.code) {
            return
        } catch { failed = true }
    }

    func updatePreference(_ name: String, json: String) async {
        guard !busy else { return }
        busy = true
        failed = false
        defer { busy = false }
        do {
            let session = try await ProgressSession.openApplicationLibrary()
            do {
                try await session.setPreference(name, json: json)
                let settings = try await session.privacySettings()
                if name == "language" {
                    let language = settings.language.flatMap { $0.isEmpty || $0 == "system" ? nil : $0 }
                    copy = try CopyCatalog(locale: language ?? Locale.preferredLanguages.first ?? "en", pluginJson: nil)
                }
                privacy = settings
            } catch { await session.close(); throw error }
            await session.close()
        } catch { failed = true }
    }

    func finishOnboarding(categories: Set<String>, secureScreen: Bool, blurCovers: Bool) async {
        guard !busy else { return }
        busy = true
        failed = false
        defer { busy = false }
        do {
            let session = try await ProgressSession.openApplicationLibrary()
            do {
                try await session.completeOnboarding(categories: categories.sorted(), secureScreen: secureScreen, blurCovers: blurCovers)
                privacy = try await session.privacySettings()
            } catch { await session.close(); throw error }
            await session.close()
        } catch { failed = true }
    }
    private func authenticateOwner(reason: String) async throws -> Bool {
        let context = LAContext()
        guard context.canEvaluatePolicy(.deviceOwnerAuthentication, error: nil) else { return false }
        authentication = context
        defer { if authentication === context { authentication = nil } }
        let accepted = try await context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: tr(reason))
        guard authentication === context, !Task.isCancelled else { throw LAError(.appCancel) }
        return accepted
    }

    func unlockWhenActive() async {
        guard !busy, locked, protection.takeAutomaticPrompt() else { return }
        await unlock()
    }

    func unlock() async {
        guard locked, !busy else { return }
        failed = false
        busy = true
        defer { busy = false }
        do {
            if try await authenticateOwner(reason: "验证身份以解锁 HentaiPark") { protection.authenticated() }
            else { failed = true }
        } catch let error as LAError where error.code == .userCancel || error.code == .systemCancel || error.code == .appCancel {
            return
        } catch { failed = true }
    }
}

@MainActor private struct ProtectedWindow: View {
    @ObservedObject var access: LibraryAccess
    @EnvironmentObject private var downloads: DownloadQueue
    @State private var windowID = UUID()
    @State private var group = 0
    @State private var destination: LibraryDestination?
    @Environment(\.scenePhase) private var phase
    #if os(macOS)
    @EnvironmentObject private var desktop: DesktopActivation
    @State private var mainWindow = false
    private var inactive: Bool { !desktop.active || !mainWindow }
    private let captured = false
    #else
    private var inactive: Bool { phase != .active }
    @State private var captured = true
    @State private var sceneIdentifier: String?
    #endif
    private func tryAutomaticUnlock() {
        guard phase == .active else { return }
        Task { await access.unlockWhenActive() }
    }

    var body: some View {
        Group {
            if let settings = access.privacy {
                if settings.adultConfirmed != true {
                    AppleOnboardingPanel(access: access, confirmingAge: true)
                } else if access.locked {
                    VStack {
                        Text(access.tr("HentaiPark 已锁定"))
                        Button(access.tr(access.failed ? "重试" : "解锁")) { Task { await access.unlock() } }.disabled(access.busy)
                    }
                    .onAppear { tryAutomaticUnlock() }
                    .onChange(of: phase) { _ in tryAutomaticUnlock() }
                    .onChange(of: access.busy) { _ in tryAutomaticUnlock() }
                } else if settings.onboarded != true {
                    let obscured = (inactive || captured) && (settings.secureScreen == true || settings.appLock == true)
                    AppleOnboardingPanel(access: access)
                        .opacity(obscured ? 0 : 1).accessibilityHidden(obscured).allowsHitTesting(!obscured)
                } else {
                    let hide = (inactive && (settings.secureScreen == true || settings.appLock == true))
                        || (captured && (settings.secureScreen == true || settings.appLock == true))
                    LibraryWindow(access: access, group: $group, destination: $destination)
                        .environment(\.blurCovers, settings.blurCovers == true)
                        .environment(\.autoTranslateContent, settings.autoTranslateContent == true)
                        .environment(\.dataSavingMode, settings.savingMode)
                        .environment(\.privacyObscured,hide)
                        .opacity(hide ? 0 : 1).accessibilityHidden(hide).allowsHitTesting(!hide)
                }
            } else if access.failed {
                Button(access.tr("重试")) { Task { await access.load() } }
            } else { ProgressView() }
        }
        #if os(macOS)
        .background(DesktopWindowActivity(main: $mainWindow))
        #else
        .environment(\.windowSceneIdentifier, sceneIdentifier)
        .background(ScreenCapture(captured: $captured, sceneIdentifier: $sceneIdentifier)
            .allowsHitTesting(false).accessibilityHidden(true))
        #endif
        .onAppear {
            if access.privacy?.adultConfirmed == true { downloads.attach(windowID) }
            Task { await access.load() }
        }
        .onChange(of: access.privacy?.adultConfirmed) { confirmed in
            if confirmed == true { downloads.attach(windowID) } else { downloads.detach(windowID) }
        }
        .onDisappear { downloads.detach(windowID) }
    }
}

#if os(macOS)
private struct LibraryNavigationKey: FocusedValueKey { typealias Value = (Int) -> Void }
private extension FocusedValues {
    var navigateLibrary: ((Int) -> Void)? {
        get { self[LibraryNavigationKey.self] }
        set { self[LibraryNavigationKey.self] = newValue }
    }
}

@MainActor private struct LibraryCommands: Commands {
    @ObservedObject var access: LibraryAccess
    @FocusedValue(\.navigateLibrary) private var navigate
    var body: some Commands {
        CommandMenu(access.tr("书库")) {
            ForEach(Array(librarySections.enumerated()), id: \.offset) { index, label in
                Button(access.tr(label)) { navigate?(index) }
                    .keyboardShortcut(KeyEquivalent(Character(String(index + 1))), modifiers: .command)
                    .disabled(navigate == nil || access.locked)
            }
        }
    }
}
#else
private struct ScreenCapture: UIViewRepresentable {
    @Binding var captured: Bool
    @Binding var sceneIdentifier: String?
    final class ScreenView: UIView {
        var changed: ((Bool, String?) -> Void)?
        func observeScene() {
            if #available(iOS 17.0, *) {
                registerForTraitChanges([UITraitSceneCaptureState.self]) { (view: ScreenView, _: UITraitCollection) in
                    view.refresh()
                }
            }
        }
        override func didMoveToWindow() {
            super.didMoveToWindow()
            NotificationCenter.default.removeObserver(self, name: UIScreen.capturedDidChangeNotification, object: nil)
            guard let screen = window?.screen else { return }
            if #unavailable(iOS 17.0) {
                NotificationCenter.default.addObserver(self, selector: #selector(refresh), name: UIScreen.capturedDidChangeNotification, object: screen)
            }
            refresh()
        }
        @objc private func refresh() {
            DispatchQueue.main.async { [weak self] in
                guard let self, let screen = self.window?.screen else { return }
                let scene = self.window?.windowScene?.session.persistentIdentifier
                if #available(iOS 17.0, *) { self.changed?(self.traitCollection.sceneCaptureState != .inactive, scene) }
                else { self.changed?(screen.isCaptured, scene) }
            }
        }
        deinit { NotificationCenter.default.removeObserver(self) }
    }
    func makeUIView(context: Context) -> ScreenView {
        let view = ScreenView()
        view.isUserInteractionEnabled = false
        view.accessibilityElementsHidden = true
        view.changed = { captured = $0; sceneIdentifier = $1 }
        view.observeScene()
        return view
    }
    func updateUIView(_ view: ScreenView, context: Context) { view.changed = { captured = $0; sceneIdentifier = $1 } }
}
#endif

private let librarySections = ["发现", "收藏", "下载", "我的"]

@MainActor
private final class LibraryModel: ObservableObject {
    @Published private(set) var works: [LibraryWork]?
    @Published private(set) var hiddenHistory = Set<LibraryWorkID>()
    @Published private(set) var failed = false
    private(set) var session: ProgressSession?
    private var generation = UUID()

    func refresh() async {
        let current = generation
        failed = false
        do {
            let opened: ProgressSession
            if let session { opened = session }
            else {
                opened = try await ProgressSession.openApplicationLibrary()
                guard generation == current, !Task.isCancelled else { await opened.close(); return }
                session = opened
            }
            let rows = try await opened.libraryWorks()
            let hidden = try await opened.hiddenHistoryIDs(rows)
            if generation == current && !Task.isCancelled { hiddenHistory = hidden; works = rows }
        } catch {
            if generation == current && !Task.isCancelled { failed = true }
        }
    }

    func close() {
        generation = UUID()
        let opened = session
        session = nil
        works = nil
        Task { await opened?.close() }
    }
}

private enum LibraryDestination {
    case authorPlaylists, reverseImage
    case tavernHistory(String)
    case sites, manageSites, localTavern, search, subscriptions, updates(Int64?), rankings, recordings, settings, categories
    case site(InstalledSite)
    case domainSearch(String)
    case references(String, [InstalledSite])
    case work(LibraryWork), chapter(ChapterKey)
}

@MainActor private struct LibraryWindow: View {
    @ObservedObject var access: LibraryAccess
    @EnvironmentObject private var downloads: DownloadQueue
    @StateObject private var model = LibraryModel()
    @StateObject private var shelf = ShelfOptions()
    @StateObject private var downloadSelection = DownloadSelection()
    @State private var homeRefresh = 0
    @State private var interactionSources = Set<String>()
    @StateObject private var siteDisplayOrder = SiteDisplayOrder()
    @Binding var group: Int
    @State private var retry = 0
    @Binding var destination: LibraryDestination?
    @State private var novelAnchor: NovelReaderAnchor?
    @State private var expandedDownloads = Set<LibraryWorkID>()
    @State private var downloadMode = "list"
    @State private var savingDownloadMode = false
    @State private var downloadModeError = false
    @State private var presentedHistory: HistoryShelf.Scope?
    @State private var historyReader: LibraryDestination?
    @State private var historyNovelAnchor: NovelReaderAnchor?
    @State private var showingComicExports = false
    @State private var scheduledBackupFailed = false
    private let labels = librarySections
    private let symbols = ["safari", "heart", "arrow.down.circle", "person.crop.circle"]
    @Environment(\.sizeCategory) private var textSize
    @Environment(\.scenePhase) private var phase
    #if os(iOS)
    @ObservedObject private var notices = SubscriptionNotifications.shared
    @Environment(\.windowSceneIdentifier) private var sceneIdentifier
    @Environment(\.privacyObscured) private var obscured

    private func openNotification() {
        guard phase == .active, !obscured, let sceneIdentifier, notices.take(scene: sceneIdentifier) else { return }
        group = 1
        destination = .subscriptions
    }
    #endif

    var body: some View {
        GeometryReader { geometry in
            let fitsColumns = geometry.size.width >= (textSize.isAccessibilityCategory ? 1024 : 740)
            #if os(iOS)
            let wide = UIDevice.current.userInterfaceIdiom == .pad && fitsColumns
            #else
            let wide = fitsColumns
            #endif
            if wide {
                HStack(spacing: 0) {
                    if geometry.size.width >= (textSize.isAccessibilityCategory ? 1280 : 1000) {
                        List {
                            ForEach(labels.indices, id: \.self) { index in
                                Button { choose(index) } label: { rootLabel(index) }
                                    .accessibilityAddTraits(group == index ? [.isSelected] : [])
                            }
                        }.listStyle(.sidebar).frame(width: 180)
                        Divider()
                    }
                    VStack(alignment: .leading) {
                        if geometry.size.width < (textSize.isAccessibilityCategory ? 1280 : 1000) { sectionPicker }
                        section(group)
                    }.frame(minWidth: 420, maxWidth: min(520, geometry.size.width * 0.44))
                    Divider()
                    detail(showBack: true).frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            } else { compact }
        }
        .environmentObject(siteDisplayOrder)
        .sheet(item: $presentedHistory) { scope in
            if let session = model.session {
                HistoryShelf(session: session, locale: access.locale, incognito: access.privacy?.incognito == true, tr: access.tr, scope: scope, resume: { work,chapter in
                    historyNovelAnchor=nil
                    historyReader = work.source=="tavern-session" ? .tavernHistory(work.workId) : .chapter(ChapterKey(source:work.source,workId:work.workId,chapterId:chapter))
                })
                #if os(iOS)
                .fullScreenCover(isPresented:historyReaderPresented){detail(showBack:true,history:true)}
                #else
                .sheet(isPresented:historyReaderPresented){detail(showBack:true,history:true)}
                #endif
            }
        }
        .sheet(isPresented: $showingComicExports) {
            if let session = model.session {
                ComicExportShelf(jobs: downloads.exports, session: session, tr: access.tr)
            }
        }
        .task(id: retry) {
            await model.refresh()
            if let session = model.session { await shelf.refresh(session) }
        }
        .onChange(of: downloads.revision) { _ in retry += 1 }
        .onReceive(NotificationCenter.default.publisher(for: .parkFavoritesChanged)) { _ in retry += 1 }
        .onReceive(NotificationCenter.default.publisher(for: .parkHistoryChanged)) { _ in retry += 1 }
        .onDisappear { model.close() }
        #if os(iOS)
        .onAppear { openNotification() }
        .onChange(of: notices.pending) { _ in openNotification() }
        .onChange(of: sceneIdentifier) { _ in openNotification() }
        .onChange(of: obscured) { _ in openNotification() }
        #endif
        .task(id: phase) {
            guard phase == .active else { return }
            #if os(iOS)
            openNotification()
            #endif
            guard let session = try? await ProgressSession.openApplicationLibrary() else { return }
            #if os(iOS)
            try? await notices.deliver(session)
            #endif
            do {
                try await session.checkScheduledBackup()
                scheduledBackupFailed = false
            } catch {
                if !Task.isCancelled { scheduledBackupFailed = true }
            }
            if let library = InstalledSources.library,
               let check = try? await session.checkFavorites(library, category: nil, force: false),
               (check.chapters ?? 0) > 0 { downloads.didEnqueue() }
            await session.close()
        }
        #if os(macOS)
        .focusedSceneValue(\.navigateLibrary, choose)
        #endif
    }

    init(access: LibraryAccess, group: Binding<Int>, destination: Binding<LibraryDestination?>) {
        self.access = access
        self._group = group
        self._destination = destination
    }

    private func choose(_ index: Int) {
        if index != group { shelf.finishSelection(); downloadSelection.finish(); destination = nil; group = index }
    }

    private var selection: Binding<Int> { Binding(get: { group }, set: choose) }

    private func rootLabel(_ index: Int) -> some View {
        Label(access.tr(labels[index]), systemImage: symbols[index])
    }

    private var sectionPicker: some View {
        Picker(access.tr("书库"), selection: selection) {
            ForEach(labels.indices, id: \.self) { index in Text(access.tr(labels[index])).tag(index) }
        }.pickerStyle(.segmented).labelsHidden().padding()
    }

    @ViewBuilder private var compact: some View {
        #if os(iOS)
        NavigationView {
            ZStack {
                NavigationLink(isActive: Binding(
                    get: { destination != nil },
                    set: { presented in if !presented { leaveChapter() } }
                )) {
                    if case .chapter? = destination {
                        detail(showBack: false)
                    } else {
                        detail(showBack: true).navigationBarHidden(true)
                    }
                } label: { EmptyView() }
                .accessibilityHidden(true)
                TabView(selection: selection) {
                    ForEach(labels.indices, id: \.self) { index in
                        section(index).tabItem { rootLabel(index) }.tag(index)
                    }
                }
            }
            .navigationTitle(access.tr(labels[group]))
            .navigationBarTitleDisplayMode(.inline)
            .navigationBarHidden(false)
        }.navigationViewStyle(.stack)
        #else
        if destination != nil { detail(showBack: true) }
        else { VStack(alignment: .leading) { sectionPicker; section(group) } }
        #endif
    }

    private func discoveryAction(_ title: String, _ icon: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 6) {
                Image(systemName: icon).font(.title3).foregroundColor(.accentColor)
                Text(access.tr(title)).font(.subheadline).multilineTextAlignment(.center)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .frame(maxWidth: .infinity, minHeight: 52)
            .contentShape(Rectangle())
        }.buttonStyle(.plain)
    }

    @ViewBuilder private func section(_ index: Int) -> some View {
        if index == 3 {
            List {
                Section {
                    Button { destination = .settings } label: { Label(access.tr("应用设置"), systemImage: "gearshape") }
                    Button { destination = .manageSites } label: { Label(access.tr("站点管理"), systemImage: "globe") }
                    Button { destination = .localTavern } label: { Label(access.tr("角色卡与世界书"), systemImage: "person.text.rectangle") }
                }
                Section {
                    Toggle(isOn: Binding(get: { access.privacy?.incognito == true }, set: { enabled in
                        Task { await access.setIncognito(enabled) }
                    })) { Label(access.tr("无痕模式"), systemImage: "eye.slash") }
                    .disabled(access.busy)
                    if access.failed { Text(access.tr("保存失败，请重试")) }
                }
            }
        } else if model.failed {
            Text(access.tr("加载失败"))
            Button(access.tr("重试")) { retry += 1 }
        } else if let rows = model.works {
            let filtered = index == 1 ? shelf.rows(rows) : index == 2 ? downloadSelection.rows(rows) : rows.filter { $0.historyMs != nil && !model.hiddenHistory.contains($0.libraryID) }
            let damaged = index == 2 && (downloadSelection.status == nil || downloadSelection.status == 4)
                ? rows.filter(\.invalidDownload) : []
            List {
                if index == 2 {
                    Button(access.tr("录制分卷")) { destination = .recordings }
                    if let session = model.session {
                        Picker(access.tr("下载"), selection: Binding(get: { downloadMode }, set: { mode in
                            guard !savingDownloadMode, mode != downloadMode else { return }
                            savingDownloadMode = true
                            Task {
                                defer { savingDownloadMode = false }
                                do { try await session.setDownloadDisplayMode(mode); downloadMode = mode; downloadModeError = false }
                                catch { downloadModeError = true }
                            }
                        })) {
                            Text(access.tr("列表")).tag("list")
                            Text(access.tr("网格")).tag("grid")
                        }.pickerStyle(.segmented).disabled(savingDownloadMode)
                         .task(id: retry) {
                             do { let mode = try await session.downloadDisplayMode(); try Task.checkCancellation(); if !savingDownloadMode { downloadMode = mode; downloadModeError = false } }
                             catch is CancellationError { } catch { downloadModeError = true }
                         }
                        if downloadModeError { Button(access.tr("重试")) { retry += 1 } }
                        DownloadControls(selection: downloadSelection, works: filtered, allWorks: rows,
                                         untypedSources: Set(rows.filter { $0.downloaded && !$0.invalidDownload && $0.itemKind == nil }.map(\.source)),
                                         session: session, tr: access.tr, showExports: { showingComicExports = true },
                                         manageCategories: { destination = .categories })
                        ForEach(damaged, id: \.libraryID) { work in
                            InvalidDownloadRow(work: work, session: session, tr: access.tr)
                        }
                    }
                }
                if index == 2 && downloads.failed {
                    Text(access.tr("下载失败"))
                    Button(access.tr("重试")) { downloads.refresh(); retry += 1 }
                }
                if index == 0 {
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: textSize.isAccessibilityCategory ? 156 : 86))], spacing: 16) {
                        discoveryAction("搜索", "magnifyingglass") { destination = .search }
                        discoveryAction("图片反搜", "photo") { destination = .reverseImage }
                            .accessibilityIdentifier("reverse-image")
                        discoveryAction("浏览历史", "clock") { presentedHistory = .all }
                        discoveryAction("排行榜", "chart.bar") { destination = .rankings }
                        discoveryAction("全部站点", "square.grid.2x2") { destination = .sites }
                        discoveryAction("订阅", "bell") { destination = .subscriptions }
                    }.padding(.vertical, 8)
                }
                if index == 1 {
                    if let session = model.session, let library = InstalledSources.library {
                        SiteFavoritesEntry(session: session, library: library, locale: access.locale,
                            incognito: access.privacy?.incognito == true, tr: access.tr)
                    }
                    Button(access.tr("书库更新")) { destination = .updates(shelf.category) }
                    Button(access.tr("播放列表")) { destination = .authorPlaylists }
                        .accessibilityIdentifier("saved-author-playlists")
                    Button(access.tr("订阅更新")) { destination = .subscriptions }
                    if let session = model.session {
                        ShelfControls(options: shelf, session: session, visible: filtered,
                            sources: Array(Set(rows.filter(\.favorite).map(\.source))).sorted(),
                            incognito: access.privacy?.incognito == true, tr: access.tr, manageCategories: { destination = .categories })
                    }
                }
                Section(header: Text(access.tr(index == 0 ? "继续看" : labels[index]))) {
                    if index == 2, let session=model.session {
                        GameQueueRows(session:session,media:downloadSelection.kind,status:downloadSelection.status,
                                      showEmpty:filtered.isEmpty && damaged.isEmpty,tr:access.tr)
                    } else if filtered.isEmpty && damaged.isEmpty { Text(access.tr(["没有继续阅读的作品","还没有收藏","没有下载任务"][index])) }
                    if index == 1, let session = model.session {
                        ShelfWorkGrid(options: shelf, works: filtered, session: session, tr: access.tr,
                            details: showDetails, open: open)
                    } else {
                        if index == 2, let session = model.session {
                            if downloadMode == "grid" {
                                LazyVGrid(columns: [GridItem(.adaptive(minimum: textSize.isAccessibilityCategory ? 220 : 145), alignment: .topLeading)], alignment: .leading, spacing: 16) {
                                    downloadRows(filtered, session: session)
                                }
                            } else { downloadRows(filtered, session: session) }
                        } else {
                            ForEach(filtered, id: \.libraryID) { work in
                                VStack(alignment: .leading, spacing: 8) {
                                    if let chapter = work.historyChapter,
                                       ["comic","novel","video","voice","bundle"].contains(work.media), work.contentDomain != "live" {
                                        Button(work.title) { open(work, chapter) }
                                    } else if work.downloaded, !work.invalidDownload, !work.chapters.isEmpty,
                                              ["comic","video","novel","bundle"].contains(work.media) {
                                        chapterDisclosure(work, session: nil)
                                    } else { Button(work.title) { showDetails(work) } }
                                }.accessibilityElement(children: .contain)
                                 .modifier(HistoryRowMenu(enabled: index == 0, work: work, session: model.session,
                                                          offersInteractions: interactionSources.contains(work.source),
                                                          tr: access.tr, detail: { showDetails(work) }))
                            }
                        }
                    }
                }
                if index == 0, let session = model.session, let library = InstalledSources.library {
                    HomeSiteGroups(session: session, library: library, interests: access.privacy?.homeCategories ?? [],
                        locale: access.locale, incognito: access.privacy?.incognito == true, revision: homeRefresh, tr: access.tr,
                        history: { presentedHistory = .domain($0) }, search: { destination = .domainSearch($0) },
                        references: { destination = .references($0, $1) },
                        capabilities: { interactionSources = Set($0.filter(\.interaction).map(\.key)) }) { destination = .site($0) }
                }
            }.modifier(HomeRefresh(enabled: index == 0, refresh: { homeRefresh += 1 }))
        } else { ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity) }
    }


    @ViewBuilder private func downloadRows(_ works: [LibraryWork], session: ProgressSession) -> some View {
        ForEach(works, id: \.libraryID) { work in
            let grid = downloadMode == "grid"
            let selected = downloadSelection.selected.contains(work.libraryID)
            let readable = work.pendingDeletion == nil && work.downloadStatus == 3 && ["comic","novel","video","bundle"].contains(work.media)
            let hasDetail = work.source != "local" && work.media != "bundle"
            let ids = work.chapters.map(\.id)
            let coverAction = DownloadTileAction.resolve(grid: grid, cover: true, canShowDetail: hasDetail, canRead: readable, saved: work.historyChapter, chapters: ids)
            let titleAction = DownloadTileAction.resolve(grid: grid, cover: false, canShowDetail: hasDetail, canRead: readable, saved: work.historyChapter, chapters: ids)
            VStack(alignment: .leading, spacing: 8) {
                if downloadSelection.selecting {
                    Button {
                        if selected { downloadSelection.selected.remove(work.libraryID) } else { downloadSelection.selected.insert(work.libraryID) }
                    } label: {
                        Label(work.title, systemImage: selected ? "checkmark.circle.fill" : "circle")
                            .frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
                    }.accessibilityLabel(Text(work.title)).accessibilityAddTraits(selected ? [.isSelected] : [])
                } else {
                    let cover = Button {
                        followDownloadAction(coverAction, work: work)
                    } label: {
                        DownloadArtwork(session: session, work: work, allowRemote: access.privacy?.savingMode.showsHomeFeeds == true)
                            .frame(width: grid ? nil : 52, height: grid ? 114 : 62)
                            .frame(maxWidth: grid ? .infinity : nil).contentShape(Rectangle())
                    }.buttonStyle(.borderless).disabled(coverAction == .unavailable)
                        .accessibilityLabel(Text(access.tr(grid ? "继续阅读" : "作品详情") + " " + work.title))
                        .accessibilityIdentifier("download-cover:" + work.source + ":" + work.workId)
                    let title = Button(work.title) {
                        followDownloadAction(titleAction, work: work)
                    }.buttonStyle(.borderless).disabled(titleAction == .unavailable)
                    if grid { cover; title } else { HStack(alignment: .center, spacing: 10) { cover; title } }
                    if !work.chapters.isEmpty { chapterDisclosure(work, session: session) }
                    downloadActions(work, session: session)
                }
            }.frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
             .accessibilityElement(children: .contain)
             .modifier(DownloadSelectionGesture(grid: grid, work: work, selection: downloadSelection, tr: access.tr))
        }
    }

    private func followDownloadAction(_ action: DownloadTileAction, work: LibraryWork) {
        guard !downloadSelection.selecting else { return }
        switch action {
        case .resume(let chapter): open(work, chapter)
        case .details: showDetails(work)
        case .unavailable: break
        }
    }

    @ViewBuilder private func chapterDisclosure(_ work: LibraryWork, session: ProgressSession?) -> some View {
        let expanded = expandedDownloads.contains(work.libraryID)
        Button {
            if expanded { expandedDownloads.remove(work.libraryID) } else { expandedDownloads.insert(work.libraryID) }
        } label: {
            HStack {
                Text(session == nil ? work.title : access.tr("下载的章节"))
                Spacer()
                Image(systemName: expanded ? "chevron.down" : "chevron.forward").accessibilityHidden(true)
            }.contentShape(Rectangle())
        }.buttonStyle(.plain).accessibilityHint(Text(access.tr(expanded ? "收起" : "展开")))
        if expanded {
            ForEach(work.chapters, id: \.id) { chapter in Button(chapter.title) { open(work, chapter.id) }.buttonStyle(.borderless) }
            if work.media == "comic", let session { ComicExportActions(jobs: downloads.exports, work: work, session: session, tr: access.tr) }
        }
    }

    @ViewBuilder private func downloadActions(_ work: LibraryWork, session: ProgressSession) -> some View {
        if work.downloaded, !work.invalidDownload {
            DownloadRemovalMenu(work: work, session: session, tr: access.tr)
            if work.pendingDeletion == nil { DownloadCategoryButton(work: work, session: session, tr: access.tr) }
        }
        if let state = work.downloadStatus, state != 3, !work.invalidDownload, work.pendingDeletion == nil {
            let resume = state == 2 || state == 4
            HStack {
                Text(access.tr(state == 4 ? "下载失败" : state == 2 ? "已暂停" : state == 1 ? "下载中" : "等待下载")).foregroundColor(.secondary)
                Spacer()
                Button(access.tr(resume ? (state == 4 ? "重试" : "继续") : "暂停")) {
                    Task { await downloads.toggle(work, resume: resume, fallback: session) }
                }.buttonStyle(.borderless).accessibilityHint(Text(work.title))
                 .accessibilityIdentifier("download-toggle:" + work.source + ":" + work.workId)
            }
        }
    }
    @ViewBuilder private func detail(showBack: Bool, history: Bool = false) -> some View {
        let route = history ? $historyReader : $destination
        let back: () -> Void = history ? { historyReader = nil; historyNovelAnchor = nil; retry += 1 } : leaveChapter
        let anchor = history ? $historyNovelAnchor : $novelAnchor
        if case .categories? = route.wrappedValue, let session = model.session {
            ShelfCategoryManager(session: session, tr: access.tr, back: back)
        } else if case .updates(let scope)? = route.wrappedValue, let session = model.session {
            FavoriteUpdatesPage(session: session, locale: access.locale, incognito: access.privacy?.incognito == true,
                                tr: access.tr, back: back, category: scope).id(scope)
        } else if case .subscriptions? = route.wrappedValue, let session = model.session {
            SubscriptionPage(session: session, locale: access.locale, incognito: access.privacy?.incognito == true, tr: access.tr, back: back)
        } else if case .rankings? = route.wrappedValue, let session = model.session {
            ChartPage(session: session, locale: access.locale, incognito: access.privacy?.incognito == true, tr: access.tr, back: back)
        } else if case .domainSearch(let domain)? = route.wrappedValue, let session = model.session {
            AggregateSearchPage(session: session, locale: access.locale, incognito: access.privacy?.incognito == true,
                                tr: access.tr, back: back, category: domain)
        } else if case .search? = route.wrappedValue, let session = model.session {
            AggregateSearchPage(session: session, locale: access.locale, incognito: access.privacy?.incognito == true,
                                tr: access.tr, back: back)
        } else if case .reverseImage? = route.wrappedValue, let session = model.session, let library = InstalledSources.library {
            ReverseImagePage(session: session, library: library, locale: access.locale,
                             incognito: access.privacy?.incognito == true, tr: access.tr, back: back)
        } else if case .authorPlaylists? = route.wrappedValue, let session = model.session, let library = InstalledSources.library {
            SavedAuthorVideoLists(session: session, library: library, incognito: access.privacy?.incognito == true, tr: access.tr, back: back)
        } else if case .recordings? = route.wrappedValue, let session = model.session {
            BroadcastRecordings(session: session, tr: access.tr, back: back)
        } else if case .localTavern? = route.wrappedValue, let session = model.session {
            TavernLibraryPage(session: session, incognito: access.privacy?.incognito == true, tr: access.tr, back: back)
        } else if case .settings? = route.wrappedValue {
            AppleSettingsPanel(access: access, session: model.session, scheduledBackupFailed: scheduledBackupFailed, back: back)
        } else if case .references(let domain, let sources)? = route.wrappedValue, let session = model.session,
                  let library = InstalledSources.library {
            ReferenceDirectory(session: session, library: library, domain: domain, sites: sources, locale: access.locale,
                incognito: access.privacy?.incognito == true, tr: access.tr, back: back)
        } else if case .sites? = route.wrappedValue, let session = model.session {
            SourceDirectory(session:session, locale:access.locale, incognito:access.privacy?.incognito==true, tr:access.tr, close:back)
        } else if case .manageSites? = route.wrappedValue, let session = model.session, let library = InstalledSources.library {
            SiteOrderView(session: session, library: library, locale: access.locale, tr: access.tr, back: back)
        } else if case .site(let site)? = route.wrappedValue, let session = model.session, let library = InstalledSources.library {
            SourceResults(session: session, library: library, site: site, locale: access.locale,
                incognito: access.privacy?.incognito == true, tr: access.tr, close: back).id(site.id)
        } else if case .tavernHistory(let sessionID)? = route.wrappedValue,let session=model.session{
            TavernSessionsPage(session:session,incognito:access.privacy?.incognito==true,tr:access.tr,close:back,initialSessionID:sessionID).id(sessionID)
        } else if case .work(let onlineWork)? = route.wrappedValue, let session = model.session {
            StoredSiteDetails(session:session,source:onlineWork.source,workId:onlineWork.workId,title:onlineWork.title,locale:access.locale,incognito:access.privacy?.incognito==true,tr:access.tr,back:back).id(onlineWork)
        } else if case .chapter(let key)? = route.wrappedValue, let session = model.session, let work = model.works?.first(where: {
            $0.source == key.source && $0.workId == key.workId
        }) {
            let offline = work.media != "voice" && !work.invalidDownload && work.chapters.contains { $0.id == key.chapterId } && work.downloaded
            let online = offline ? nil : InstalledSources.library
            if work.media == "bundle" {
                BundleReaderPage(session: session, work: work, chapter: key.chapterId, incognito: access.privacy?.incognito == true,
                    tr: access.tr, back: back).id(key)
            } else if !offline && online==nil {
                Text(access.tr("站点加载失败，请重试"))
            } else if work.media == "novel" {
                NovelReader(session: session, key: key, work: work, incognito: access.privacy?.incognito == true,
                             locale: access.locale, showBack: showBack, tr: access.tr, back: back, library:online,
                             changeChapter: { route.wrappedValue = .chapter($0) }, navigationAnchor: anchor).id(key)
            } else if work.media == "voice", let online {
                StoredVoiceReader(session: session, library: online, key: key,
                    title: work.chapters.first { $0.id == key.chapterId }?.title ?? work.title, workTitle:work.title,
                    incognito: access.privacy?.incognito == true, showBack: showBack,
                    tr: access.tr, back: back).id(key)
            } else if work.media == "video" {
                MovieReader(key: key, title: work.chapters.first(where: { $0.id == key.chapterId })?.title ?? work.title,
                             incognito: access.privacy?.incognito == true, showBack: showBack, tr: access.tr, back: back, library:online).id(key)
            } else {
                PageReader(incognito:access.privacy?.incognito==true,tr:access.tr,session:session,key:key,work:work,showBack:showBack,back:back,library:online,changeChapter: { route.wrappedValue = .chapter($0) }).id(key)
            }
        } else { Text(access.tr("选择作品")).foregroundColor(.secondary) }
    }

    private var historyReaderPresented:Binding<Bool> {
        Binding(get:{historyReader != nil},set:{shown in if !shown{historyReader=nil;historyNovelAnchor=nil}})
    }
    private func leaveChapter() {
        if destination != nil { destination = nil; retry += 1 }
    }

    private func showDetails(_ work:LibraryWork){
        destination = work.source=="tavern-session" ? .tavernHistory(work.workId):.work(work)
    }
    private func open(_ work: LibraryWork, _ chapter: String) {
        if work.source=="tavern-session"{destination = .tavernHistory(work.workId);return}
        destination = .chapter(ChapterKey(source: work.source, workId: work.workId, chapterId: chapter))
    }
}

#if os(iOS)
@MainActor private struct ReaderHardwareKeys: UIViewRepresentable {
    let rtl: Bool
    let vertical: Bool
    let showsPageButtons: Bool
    let canAdvance: (Int32) -> Bool
    let advance: (Int32) -> Void

    func makeUIView(context: Context) -> Target { Target() }

    func updateUIView(_ target: Target, context: Context) {
        let horizontal: Int32 = rtl ? 1 : -1
        var steps = [UIKeyCommand.inputLeftArrow: horizontal, UIKeyCommand.inputRightArrow: -horizontal]
        if !showsPageButtons {
            steps[UIKeyCommand.inputPageUp] = -1
            steps[UIKeyCommand.inputPageDown] = 1
        }
        if vertical {
            steps[UIKeyCommand.inputUpArrow] = -1
            steps[UIKeyCommand.inputDownArrow] = 1
        }
        target.advance = advance
        target.updateCommands(steps.filter { canAdvance($0.value) })
    }

    static func dismantleUIView(_ target: Target, coordinator: ()) { target.detach() }

    final class Target: UIView {
        private var steps: [String: Int32] = [:]
        private weak var owner: UIViewController?
        private var commands: [UIKeyCommand] = []
        private let identifier = UUID().uuidString
        var advance: ((Int32) -> Void)?
        override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? { nil }

        func updateCommands(_ values: [String: Int32]) {
            guard values != steps || owner == nil else { return }
            steps = values
            install()
        }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            install()
        }

        private func install() {
            detach()
            guard let window, !steps.isEmpty else { return }
            var responder = next
            while let current = responder, !(current is UIViewController) { responder = current.next }
            guard let controller = responder as? UIViewController else { return }
            owner = controller
            NotificationCenter.default.addObserver(self, selector: #selector(turn(_:)),
                                                  name: .parkReaderHardwareKey, object: window)
            for key in steps.keys.sorted() {
                let command = UIKeyCommand(title: "", action: #selector(UIWindow.parkReaderTurn(_:)),
                                           input: key, modifierFlags: [], propertyList: identifier)
                command.wantsPriorityOverSystemBehavior = true
                command.allowsAutomaticMirroring = false
                controller.addKeyCommand(command)
                commands.append(command)
            }
        }

        func detach() {
            NotificationCenter.default.removeObserver(self, name: .parkReaderHardwareKey, object: nil)
            for command in commands { owner?.removeKeyCommand(command) }
            commands.removeAll()
            owner = nil
        }

        @objc private func turn(_ event: Notification) {
            guard window?.isKeyWindow == true, owner?.presentedViewController == nil,
                  let command = event.userInfo?["command"] as? UIKeyCommand,
                  command.propertyList as? String == identifier, let input = command.input,
                  let delta = steps[input] else { return }
            advance?(delta)
        }
    }
}

private extension Notification.Name {
    static let parkReaderHardwareKey = Notification.Name("park.reader.hardwareKey")
}

private extension UIWindow {
    @objc func parkReaderTurn(_ command: UIKeyCommand) {
        NotificationCenter.default.post(name: .parkReaderHardwareKey, object: self, userInfo: ["command": command])
    }
}
#endif

@MainActor struct PageReader: View {
    let incognito:Bool
    let tr:(String)->String
    let session: ProgressSession
    let key: ChapterKey
    let work: LibraryWork
    let showBack: Bool
    let back: () -> Void
    var library:SourceLibrary? = nil
    var initialPage: Int? = nil
    var changeChapter: ((ChapterKey) -> Void)?
    @State private var images: ChapterImages?
    @State private var image: CGImage?
    @State private var current: Int32 = 0
    @State private var count: Int32 = 0
    @State private var sliderPage: Double?
    @State private var requested: Int32?
    @State private var retry = 0
    @State private var busy = true
    @State private var failed = false

    private struct VisibleRead { let token:UUID;let turn:PageTurn }
    @State private var visibleRead:VisibleRead?
    @State private var prefetch:Task<Void,Never>?
    @State private var appearance: ComicAppearance?
    @State private var showAppearance = false
    @State private var orientationBeforeAppearance: String?
    @State private var controlsVisible = true
    @StateObject private var display = ReaderDisplayActivity()
    #if os(iOS)
    @State private var orientationDenied = false
    #endif
    @Environment(\.scenePhase) private var phase
    @Environment(\.privacyObscured) private var obscured
    @State private var readingSettings: ComicReadingSettings?
    @State private var savingMode = false
    @State private var modeError = false
    @State private var settingsRevision = 0
    @State private var scrollTarget: Int32?
    @State private var pageAspects = [Double]()
    @State private var landscape = false
    @State private var trailingHalf = false
    @State private var zoomAnchor: UnitPoint?
    private struct OriginalSelection: Identifiable { let id: Int32 }
    @State private var originalSelection: OriginalSelection?
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var spreads: [ComicSpread] {
        let dual = appearance?.dual == "always" || (appearance?.dual == "landscape" && landscape)
        return ComicSpread.pages(aspects: pageAspects, dual: dual, coverSingle: appearance?.coverSingle != false,
                                 splitWide: appearance?.splitWide == true, rtl: readingSettings?.effective == .rightToLeft)
    }

    private func ordinal(in pages: [ComicSpread]) -> Int? {
        guard let first = pages.firstIndex(where: { $0.first == current || $0.second == current }) else { return nil }
        if trailingHalf, pages[first].half != nil, first + 1 < pages.count, pages[first + 1].first == current { return first + 1 }
        return first
    }

    private func changeMode(_ operation: @escaping () async throws -> Void) {
        guard !savingMode else { return }
        savingMode = true
        Task {
            defer { savingMode = false }
            do { try await operation(); modeError = false }
            catch { modeError = true }
        }
    }

    private var modeMenu: some View {
        Menu(tr("阅读设置")) {
            if let appearance {
                Button(tr("外观")) {
                    orientationBeforeAppearance = appearance.orientation
                    showAppearance = true
                }
            }
            if let settings = readingSettings {
                Picker(tr("阅读模式（仅本作）"), selection: Binding(
                    get: { settings.effective },
                    set: { value in changeMode { try await session.setComicMode(key, mode: value) } }
                )) {
                    ForEach(ComicReadingMode.allCases, id: \.self) { mode in
                        Text(tr(mode.label)).tag(mode)
                    }
                }
                if settings.workMode != nil {
                    if settings.workMode != settings.defaultMode {
                        Button(tr("设为默认")) { changeMode { try await session.promoteComicMode(key) } }
                    }
                    Button(tr("跟随默认")) { changeMode { try await session.setComicMode(key, mode: nil) } }
                }
            } else {
                Button(tr("重试")) { settingsRevision += 1 }
            }
        }.disabled(savingMode)
    }

    var body: some View {
        VStack {
            if controlsVisible {
                HStack {
                    if showBack { Button(tr("返回"), action: back) }
                    Text(work.title).lineLimit(2)
                    Spacer()
                    modeMenu
                    if count > 0 { Text("\(current + 1) / \(count)").monospacedDigit() }
                }.padding()
            }
            if modeError {
                Button(tr("保存失败，请重试")) { modeError = false; settingsRevision += 1 }
            }
            if failed {
                Text(tr("加载失败"))
                Button(tr("重试")) { retry += 1 }
                Spacer()
            } else if readingSettings?.effective == .vertical, let images, count > 0 {
                ComicPageStrip(session: session, images: images, appearance: appearance, count: count, aspects: pageAspects,
                               initial: current, jump: scrollTarget, tr: tr,
                               original: { originalSelection = OriginalSelection(id: $0) },
                               measured: { page, aspect in
                                   if pageAspects.indices.contains(Int(page)), pageAspects[Int(page)] == 0 {
                                       pageAspects[Int(page)] = aspect
                                   }
                               }) { index in
                    if let requested, scrollTarget != nil, index != requested { return }
                    if current != index && requested != index { turn(index, scroll: false) }
                }.background(readerBackground)
                .task(id:visibleRead?.token){await saveVisiblePage()}
                .modifier(ReaderTaps(tap: tapped, doubleTap: magnify))
                .scaleEffect(zoomAnchor == nil ? 1 : 2, anchor: zoomAnchor ?? .center).clipped()
            } else if let image {
                GeometryReader { area in
                    let pages = spreads
                    let spread = ordinal(in: pages).map { pages[$0] }
                    HStack(spacing: 0) {
                        if let spread, let other = spread.second, let images {
                            let pair = readingSettings?.effective == .rightToLeft ? [other, spread.first] : [spread.first, other]
                            ForEach(pair, id: \.self) { page in
                                Group {
                                    if page == current { ReaderArtwork(image: image, appearance: appearance) }
                                    else {
                                        ComicStripImage(session: session, chapter: images, index: page, tr: tr, appearance: appearance) { aspect in
                                            if pageAspects.indices.contains(Int(page)), pageAspects[Int(page)] == 0 {
                                                pageAspects[Int(page)] = aspect
                                            }
                                        }
                                    }
                                }.frame(width: area.size.width / 2, height: area.size.height)
                                .accessibilityIdentifier("reader-page-" + String(page + 1))
                                .contentShape(Rectangle()).contextMenu { originalButton(page) }
                            }
                        } else {
                            ZStack {
                                ReaderArtwork(image: halfImage(image, spread?.half), appearance: appearance)
                                    .id(current)
                                    .transition(.opacity)
                            }
                            .frame(width: area.size.width, height: area.size.height)
                            .contentShape(Rectangle()).contextMenu { originalButton(current) }
                        }
                    }.environment(\.layoutDirection, .leftToRight)
                    .accessibilityElement(children: .contain)
                    .accessibilityIdentifier("reading-canvas")
                    .scaleEffect(zoomAnchor == nil ? 1 : 2, anchor: zoomAnchor ?? .center).clipped()
                    .background(readerBackground).contentShape(Rectangle())
                    .modifier(ReaderTaps(tap: tapped, doubleTap: magnify))
                    .simultaneousGesture(DragGesture(minimumDistance: 35).onEnded { drag in
                        guard !busy, zoomAnchor == nil, abs(drag.translation.width) > abs(drag.translation.height) else { return }
                        let next = (drag.translation.width < 0) != (readingSettings?.effective == .rightToLeft)
                        advance(next ? 1 : -1)
                    })
                }
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("reader-viewport")
                .task(id:visibleRead?.token){await saveVisiblePage()}
            } else { ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity) }
            if controlsVisible {
                if count > 1 {
                    Slider(value: Binding(get: { sliderPage ?? Double(current) }, set: { sliderPage = $0 }),
                        in: 0...Double(count - 1), step: 1, onEditingChanged: { editing in
                            if !editing, let sliderPage {
                                self.sliderPage = nil
                                turn(Int32(sliderPage.rounded()))
                            }
                        }, label: { Text(tr("页码")) }).accessibilityIdentifier("reader-progress").padding(.horizontal)
                }
                HStack {
                    Button(tr("上一页")) { advance(-1) }.disabled(busy || !canAdvance(-1))
                        #if os(macOS)
                        .keyboardShortcut(readingSettings?.effective == .rightToLeft ? .rightArrow : .leftArrow, modifiers: [])
                        #else
                        .keyboardShortcut(.pageUp, modifiers: [])
                        #endif
                    Spacer()
                    if changeChapter != nil && work.chapters.count > 1 {
                        Menu(tr("章节")) {
                            Button(tr("上一章")) { openAdjacent(-1) }.disabled(adjacent(-1) == nil)
                            Button(tr("下一章")) { openAdjacent(1) }.disabled(adjacent(1) == nil)
                        }.disabled(busy)
                        Spacer()
                    }
                    Button(tr("下一页")) { advance(1) }.disabled(busy || !canAdvance(1))
                        #if os(macOS)
                        .keyboardShortcut(readingSettings?.effective == .rightToLeft ? .leftArrow : .rightArrow, modifiers: [])
                        #else
                        .keyboardShortcut(.pageDown, modifiers: [])
                        #endif
                }.environment(\.layoutDirection, readingSettings?.effective == .rightToLeft ? .rightToLeft : .leftToRight)
                 .padding()
            } else if appearance?.showPageNumber != false && count > 0 {
                Text("\(current + 1) / \(count)").font(.caption).monospacedDigit()
            }
        }
        #if os(iOS)
        .statusBar(hidden: !controlsVisible)
        .background {
            if phase == .active, !obscured, originalSelection == nil, !showAppearance, zoomAnchor == nil {
                ReaderHardwareKeys(rtl: readingSettings?.effective == .rightToLeft,
                                   vertical: readingSettings?.effective == .vertical,
                                   showsPageButtons: controlsVisible,
                                   canAdvance: { !busy && canAdvance($0) }, advance: { advance($0) })
            }
        }
        .background(ReaderSceneOrientation(preference: obscured ? "auto" : orientationBeforeAppearance ?? appearance?.orientation ?? "auto") { orientationDenied = $0 })
        .overlay(alignment: .top) {
            if controlsVisible && orientationDenied {
                Text(tr("当前窗口的方向由系统管理")).font(.caption).padding(6).background(.regularMaterial)
            }
        }
        #else
        .background(ReaderKeyboard { keyCode in
            guard !busy, !obscured, originalSelection == nil, !showAppearance, zoomAnchor == nil else { return false }
            let delta: Int32
            switch keyCode {
            case 123: delta = readingSettings?.effective == .rightToLeft ? 1 : -1
            case 124: delta = readingSettings?.effective == .rightToLeft ? -1 : 1
            case 116: delta = -1
            case 121: delta = 1
            case 125 where readingSettings?.effective == .vertical: delta = 1
            case 126 where readingSettings?.effective == .vertical: delta = -1
            default: return false
            }
            advance(delta)
            return true
        })
        #endif
        .background(GeometryReader { area in
            Color.clear.onAppear { landscape = area.size.width > area.size.height }
                .onChange(of: area.size) { landscape = $0.width > $0.height }
        })
        .task(id: retry) { await load() }
         .task(id: settingsRevision) {
            do {
                let settings = try await session.comicReadingSettings(key)
                let view = try await session.comicAppearance()
                try Task.checkCancellation()
                let cropChanged = (appearance?.crop ?? false) != view.crop
                appearance = view
                readingSettings = settings
                if cropChanged { retry += 1 }
                modeError = false
            } catch { if !Task.isCancelled { modeError = true } }
         }
         .onReceive(NotificationCenter.default.publisher(for: .parkReaderModeChanged)) { _ in settingsRevision += 1 }
         .sheet(isPresented: $showAppearance, onDismiss: { orientationBeforeAppearance = nil }) {
            if let appearance { ReaderAppearanceForm(original: appearance, vertical: readingSettings?.effective == .vertical, session: session, tr: tr) }
         }
         .sheet(item: $originalSelection) { selection in
             if let images { OriginalPageActions(session: session, images: images, index: selection.id, tr: tr) }
         }
         .onAppear { display.set(holdingDisplay) }
         .onChange(of: holdingDisplay) { display.set($0) }
         .onDisappear { display.set(false); stopPrefetch() }
         .onChange(of:phase){state in if state != .active {stopPrefetch()} else {recheckVisiblePage()}}
         .onChange(of:obscured){hidden in if hidden {stopPrefetch()} else {recheckVisiblePage()}}
         .onChange(of:incognito){_ in visibleRead=nil;stopPrefetch()}
         .onReceive(NotificationCenter.default.publisher(for:.parkComicImageOptions)){_ in
             stopPrefetch()
             if !busy,!failed,image != nil,let images {startPrefetch(images,after:current)}
         }
    }

    private func saveVisiblePage() async {
        guard let ticket=visibleRead, image != nil,!failed,!busy,!incognito,!obscured,phase == .active,
              Int64(current)==ticket.turn.pageIndex,ticket.turn.key==key else{return}
        do{
            try Task.checkCancellation()
            _ = try await session.turnReaderPage(ticket.turn)
            if visibleRead?.token==ticket.token {visibleRead=nil}
        }catch{if !Task.isCancelled && visibleRead?.token==ticket.token {requested=current;failed=true}}
    }
    private func recheckVisiblePage() {
        if let pending=visibleRead {visibleRead=VisibleRead(token:UUID(),turn:pending.turn)}
    }
    private func stopPrefetch(){prefetch?.cancel();prefetch=nil}
    private func startPrefetch(_ chapter:ChapterImages,after index:Int32) {
        stopPrefetch()
        guard phase == .active,!obscured,!incognito,index+1<chapter.count() else{return}
        let crop=appearance?.crop == true
        prefetch=Task { try? await session.prefetchComicPages(chapter,after:index,crop:crop) }
    }

    private var holdingDisplay: Bool { phase == .active && !obscured && appearance?.keepAwake == true }
    private func originalButton(_ index: Int32) -> some View {
        Button(tr("第 {value0} 页").replacingOccurrences(of: "{value0}", with: String(index + 1))) {
            originalSelection = OriginalSelection(id: index)
        }
    }
    private var readerBackground: Color {
        switch appearance?.background { case "white": return .white; case "gray": return .gray; default: return .black }
    }

    private func adjacent(_ offset: Int) -> OfflineChapter? {
        guard changeChapter != nil, let index = work.chapters.firstIndex(where: { $0.id == key.chapterId }),
              work.chapters.indices.contains(index + offset) else { return nil }
        return work.chapters[index + offset]
    }

    private func openAdjacent(_ offset: Int) {
        guard !busy, let next = adjacent(offset) else { return }
        changeChapter?(ChapterKey(source: key.source, workId: key.workId, chapterId: next.id))
    }

    private func canAdvance(_ delta: Int32) -> Bool {
        if readingSettings?.effective != .vertical {
            let pages = spreads
            if let i = ordinal(in: pages) { return pages.indices.contains(i + Int(delta)) || adjacent(Int(delta)) != nil }
        }
        return (0..<count).contains(current + delta) || adjacent(Int(delta)) != nil
    }

    private func tapped(_ point: UnitPoint) {
        guard zoomAnchor == nil else { return }
        switch appearance?.tap(x: Double(point.x), y: Double(point.y), mode: readingSettings?.effective ?? .leftToRight) {
        case .next: if !busy { advance(1) }
        case .previous: if !busy { advance(-1) }
        default: controlsVisible.toggle()
        }
    }

    private func magnify(_ point: UnitPoint) { zoomAnchor = zoomAnchor == nil ? point : nil }

    private func halfImage(_ image: CGImage, _ half: ComicSpread.Half?) -> CGImage {
        guard let half, image.width >= 2 else { return image }
        let mid = image.width / 2
        let x = half == .left ? 0 : mid
        return image.cropping(to: CGRect(x: x, y: 0, width: half == .left ? mid : image.width - mid, height: image.height)) ?? image
    }

    private func advance(_ delta: Int32) {
        if readingSettings?.effective != .vertical {
            let pages = spreads
            if let i = ordinal(in: pages) {
                let target = i + Int(delta)
                guard pages.indices.contains(target) else { openAdjacent(Int(delta)); return }
                let next = pages[target]
                let lastHalf = next.half != nil && target > 0 && pages[target - 1].first == next.first
                if next.first == current { trailingHalf = lastHalf }
                else { turn(next.first, trailing: lastHalf) }
                return
            }
        }
        let next = current + delta
        if (0..<count).contains(next) { turn(next) }
        else { openAdjacent(Int(delta)) }
    }

    private func turn(_ index: Int32, scroll: Bool = true, trailing: Bool = false) {
        guard (0..<count).contains(index) else { return }
        stopPrefetch();visibleRead=nil
        trailingHalf = trailing
        zoomAnchor = nil
        if scroll { scrollTarget = index } else { scrollTarget = nil }
        busy = true
        requested = index
        retry += 1
    }

    @MainActor private func load() async {
        stopPrefetch();visibleRead=nil
        busy = true
        failed = false
        defer { if !Task.isCancelled { busy = false } }
        do {
            let chapter: ChapterImages
            if let images { chapter = images }
            else if let library {
                chapter=try await session.comicPages(library,key:key)
                images=chapter
            }
            else {
                let cache = try FileManager.default.url(for: .cachesDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
                chapter = try await session.chapterImages(key, cache: cache)
                images = chapter
            }
            let total = chapter.count()
            guard total > 0 else { throw CocoaError(.fileReadCorruptFile) }
            let index: Int32
            if let requested { index = requested }
            else if let initialPage, count == 0 { index = Int32(clamping: min(max(initialPage, 0), Int(total - 1))) }
            else {
                let previous = try await session.read(key)
                let history = work.historyChapter == key.chapterId ? work.historyPage : 0
                index = Int32(max(0, min(Int64(total - 1), previous?.pageIndex ?? history)))
            }
            let asset = try await session.pageImage(chapter, index: index, crop: appearance?.crop == true)
            let pixels = try await decodedPage(asset,maxSize:4096)
            try Task.checkCancellation()
            if (requested != nil || count == 0 && (initialPage != nil || work.historyChapter != key.chapterId)) && !incognito {
                let turn = PageTurn(key: key, historyChapterId: key.chapterId,
                    chapterTitle: work.chapters.first(where: { $0.id == key.chapterId })?.title,
                    pageIndex: Int64(index), pageCount: Int64(total), updatedMs: Int64(Date().timeIntervalSince1970 * 1000))
                // A decoded page becomes eligible only when its viewport has actually appeared.
                visibleRead=VisibleRead(token:UUID(),turn:turn)
            }
            try Task.checkCancellation()
            if pageAspects.count != total { pageAspects = chapter.aspects() }
            if pageAspects.indices.contains(Int(index)), pageAspects[Int(index)] == 0 {
                pageAspects[Int(index)] = Double(pixels.width) / Double(pixels.height)
            }
            withAnimation(!reduceMotion && appearance?.animated != false && requested != nil && readingSettings?.effective != .vertical ? .easeOut(duration: 0.18) : nil) {
                image = pixels
                current = index
            }
            count = total
            requested = nil
            startPrefetch(chapter,after:index)
        } catch { if !Task.isCancelled { failed = true } }
    }
}

private struct ComicContentTop: PreferenceKey {
    static var defaultValue: CGFloat? { nil }
    static func reduce(value: inout CGFloat?, nextValue: () -> CGFloat?) {
        if let next = nextValue() { value = next }
    }
}

@MainActor private struct ComicPageStrip: View {
    let session: ProgressSession
    let images: ChapterImages
    let appearance: ComicAppearance?
    let count: Int32
    let aspects: [Double]
    let initial: Int32
    let jump: Int32?
    let tr: (String) -> String
    let original: (Int32) -> Void
    let measured: (Int32, Double) -> Void
    let visible: (Int32) -> Void
    @State private var initialized = false
    @State private var aligningTo: Int32?
    @State private var openingAspect: Double?

    @State private var lastTop: CGFloat?
    /// Aspects of decoded pages, which differ from the source's sizes when white margins are cropped.
    @State private var loaded = [Int: Double]()
    @Namespace private var viewport
    @Environment(\.displayScale) private var displayScale
    private var gap: CGFloat { CGFloat(appearance?.gap ?? 0) }

    private func knownAspect(_ index: Int) -> Double? {
        guard aspects.indices.contains(index), aspects[index].isFinite, aspects[index] > 0 else { return nil }
        return aspects[index]
    }

    // initial follows the current page. Keep the placeholder stable throughout a reading session.
    private var placeholderAspect: Double { openingAspect ?? knownAspect(Int(initial)) ?? 0.72 }

    private func pageHeight(_ n: Int, width: CGFloat) -> CGFloat {
        width / CGFloat(loaded[n] ?? knownAspect(n) ?? placeholderAspect)
    }

    /// Start of every page in the content, followed by the content height.
    private func layout(width: CGFloat) -> [CGFloat] {
        var result = [CGFloat]()
        var y: CGFloat = 0
        for n in 0..<Int(count) {
            result.append(y)
            y += pageHeight(n, width: width) + gap
        }
        result.append(max(y - gap, 0))
        return result
    }

    fileprivate static func scrollOffset(of page: Int32, tops: [CGFloat], viewport: CGFloat) -> CGFloat {
        guard tops.count > 1 else { return 0 }
        let start = tops[min(max(Int(page), 0), tops.count - 2)]
        return min(start, max(tops[tops.count - 1] - viewport, 0))
    }

    fileprivate static func visiblePage(top: CGFloat, tops: [CGFloat], viewport: CGFloat,
                                        waitingFor target: Int32?) -> Int32? {
        guard viewport > 0, tops.count > 1, top.isFinite else { return nil }
        if let target {
            guard abs(top + scrollOffset(of: target, tops: tops, viewport: viewport)) <= 2 else { return nil }
            return target
        }
        let last = tops.count - 2
        let content = tops[last + 1]
        if content > viewport, -top + viewport >= content - 2 { return Int32(last) }
        let line = -top + viewport * 0.1
        var low = 0, high = last
        while low < high {
            let middle = (low + high + 1) / 2
            if tops[middle] <= line { low = middle } else { high = middle - 1 }
        }
        return Int32(low)
    }

    private func align(_ page: Int32, tops: [CGFloat], height: CGFloat, using reader: ScrollViewProxy) {
        let offset = Self.scrollOffset(of: page, tops: tops, viewport: height)
        if let lastTop {
            aligningTo = abs(lastTop + offset) <= 2 ? nil : page
        } else {
            aligningTo = offset == 0 ? nil : page
        }
        reader.scrollTo(Int(page), anchor: .top)
    }

    var body: some View {
        GeometryReader { area in
            let tops = layout(width: area.size.width)
            ScrollViewReader { reader in
                ScrollView {
                    LazyVStack(spacing: gap) {
                        ForEach(0..<Int(count), id: \.self) { n in
                            ComicStripImage(session: session, chapter: images, index: Int32(n), tr: tr, appearance: appearance,
                                            measured: { aspect in
                                                if loaded[n] != aspect { loaded[n] = aspect }
                                                measured(Int32(n), aspect)
                                            },
                                            // Rounded up to 256 px so resizing a window does not re-decode on every frame.
                                            fitWidth: area.size.width > 0 ? Int((area.size.width * displayScale / 256).rounded(.up)) * 256 : nil)
                                .frame(width: area.size.width, height: pageHeight(n, width: area.size.width))
                                .accessibilityIdentifier("reader-page-" + String(n + 1))
                                .contentShape(Rectangle()).contextMenu {
                                    Button(tr("第 {value0} 页").replacingOccurrences(of: "{value0}", with: String(n + 1))) { original(Int32(n)) }
                                }
                        }
                    }
                    .background(GeometryReader { content in
                        Color.clear.preference(key: ComicContentTop.self,
                                               value: content.frame(in: .named(viewport)).minY)
                    })
                }
                .coordinateSpace(name: viewport)
                .accessibilityIdentifier("reader-scroll-viewport")
                .onAppear {
                    if openingAspect == nil { openingAspect = placeholderAspect }
                    initialized = true
                    align(initial, tops: tops, height: area.size.height, using: reader)
                }
                .onChange(of: jump) { value in
                    if let value {
                        align(value, tops: tops, height: area.size.height, using: reader)
                    }
                }
                .onChange(of: area.size) { _ in
                    align(aligningTo ?? jump ?? initial, tops: tops, height: area.size.height, using: reader)
                }
                .onChange(of: gap) { _ in
                    align(aligningTo ?? jump ?? initial, tops: tops, height: area.size.height, using: reader)
                }
                .onChange(of: aspects) { _ in
                    if let aligningTo { align(aligningTo, tops: tops, height: area.size.height, using: reader) }
                }
                .onChange(of: loaded) { _ in
                    if let aligningTo { align(aligningTo, tops: tops, height: area.size.height, using: reader) }
                }
                .modifier(ComicScrollProgress(tops: tops, height: area.size.height,
                                              initialized: initialized, aligningTo: $aligningTo,
                                              lastTop: $lastTop, visible: visible))
            }
        }
    }
}

@MainActor private struct ComicScrollProgress: ViewModifier {
    let tops: [CGFloat]
    let height: CGFloat
    let initialized: Bool
    @Binding var aligningTo: Int32?
    @Binding var lastTop: CGFloat?
    let visible: (Int32) -> Void
    @State private var userScrolling = false

    func body(content: Content) -> some View {
        #if os(iOS)
        if #available(iOS 18, *) {
            content
                .onScrollGeometryChange(for: Int32.self) { geometry in
                    ComicPageStrip.visiblePage(top: -geometry.visibleRect.minY, tops: tops,
                                               viewport: height, waitingFor: nil) ?? 0
                } action: { _, page in
                    if initialized && userScrolling { visible(page) }
                }
                .onScrollPhaseChange { _, phase, context in
                    let following = phase == .interacting || phase == .decelerating
                    if initialized, following || userScrolling,
                       let page = ComicPageStrip.visiblePage(top: -context.geometry.visibleRect.minY,
                                                            tops: tops, viewport: height, waitingFor: nil) {
                        aligningTo = nil
                        visible(page)
                    }
                    userScrolling = following
                }
        } else { measured(content) }
        #else
        measured(content)
        #endif
    }

    private func measured(_ content: Content) -> some View {
        content.task(id: aligningTo) {
            // Lazy stacks can settle outside the tolerance. Resume tracking on the next scroll.
            guard let target = aligningTo else { return }
            try? await Task.sleep(nanoseconds: 500_000_000)
            if !Task.isCancelled && aligningTo == target { aligningTo = nil }
        }.onPreferenceChange(ComicContentTop.self) { top in
            lastTop = top
            guard initialized, let top,
                  let page = ComicPageStrip.visiblePage(top: top, tops: tops, viewport: height,
                                                       waitingFor: aligningTo) else { return }
            aligningTo = nil
            visible(page)
        }
    }
}

@MainActor private struct ComicStripImage: View {
    let session: ProgressSession
    let chapter: ChapterImages
    let index: Int32
    let tr: (String) -> String
    let appearance: ComicAppearance?
    var measured: ((Double) -> Void)? = nil
    /// Target width in pixels for the vertical strip; nil keeps the long-edge bound used by paged layouts.
    var fitWidth: Int? = nil
    @State private var pixels: CGImage?
    @State private var failed = false
    @State private var attempt = 0
    var body: some View {
        Group {
            if let pixels { ReaderArtwork(image: pixels, appearance: appearance) }
            else if failed { Button(tr("重试")) { attempt += 1 } }
            else { ProgressView() }
        }.task(id: "\(attempt)-\(appearance?.crop == true)-\(fitWidth ?? 0)") {
            failed = false
            do {
                let asset = try await session.pageImage(chapter, index: index, crop: appearance?.crop == true)
                let image: CGImage
                if let fitWidth { image = try await decodedPage(asset, fitWidth: fitWidth) }
                else { image = try await decodedPage(asset, maxSize: 4096) }
                try Task.checkCancellation()
                measured?(Double(image.width) / Double(image.height))
                pixels = image
            } catch { if !Task.isCancelled { failed = true } }
        }.onDisappear { pixels = nil }
    }
}

func decodedPage(_ asset:PageImage,maxSize:Int) async throws -> CGImage {
    try await Task.detached {
        try withExtendedLifetime(asset) {
            try thumbnail(at: URL(fileURLWithPath: try asset.path()), maxSize: maxSize)
        }
    }.value
}

/// Decodes a vertical-strip page at the given pixel width, never upscaling and capping the total pixels.
func decodedPage(_ asset: PageImage, fitWidth width: Int) async throws -> CGImage {
    try await Task.detached {
        try withExtendedLifetime(asset) { () throws -> CGImage in
            let url = URL(fileURLWithPath: try asset.path())
            return try thumbnail(at: url, maxSize: stripPixelSize(at: url, width: width))
        }
    }.value
}

private func stripPixelSize(at url: URL, width: Int) -> Int {
    guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
          let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
          var w = (properties[kCGImagePropertyPixelWidth] as? NSNumber)?.doubleValue,
          var h = (properties[kCGImagePropertyPixelHeight] as? NSNumber)?.doubleValue,
          w > 0, h > 0 else { return 4096 }
    if let orientation = (properties[kCGImagePropertyOrientation] as? NSNumber)?.intValue, (5...8).contains(orientation) {
        swap(&w, &h)
    }
    let scale = min(1, Double(max(width, 1)) / w, (4096.0 * 4096 / (w * h)).squareRoot())
    return max(1, Int(max(w, h) * scale))
}

func thumbnail(at url: URL, maxSize: Int) throws -> CGImage {
    let options: [CFString: Any] = [
        kCGImageSourceCreateThumbnailFromImageAlways: true,
        kCGImageSourceCreateThumbnailWithTransform: true,
        kCGImageSourceShouldCacheImmediately: true,
        kCGImageSourceThumbnailMaxPixelSize: maxSize
    ]
    guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
          let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
    else { throw CocoaError(.fileReadCorruptFile) }
    return image
}

struct AppleCategoryOption: Identifiable {
    let id: String
    let label: String
}

let appleCategoryOptions: [AppleCategoryOption] = [
    AppleCategoryOption(id: "feed", label: "吃瓜"), AppleCategoryOption(id: "doujin", label: "本子"),
    AppleCategoryOption(id: "anime", label: "里番"), AppleCategoryOption(id: "aiDrama", label: "AI短剧"),
    AppleCategoryOption(id: "jav", label: "JAV"), AppleCategoryOption(id: "adult", label: "成人视频"),
    AppleCategoryOption(id: "shortvideo", label: "短视频"), AppleCategoryOption(id: "recording", label: "录播"),
    AppleCategoryOption(id: "gallery", label: "三次元美图"), AppleCategoryOption(id: "illustration", label: "二次元美图"),
    AppleCategoryOption(id: "game", label: "游戏资源"), AppleCategoryOption(id: "onlineGame", label: "在线游戏"),
    AppleCategoryOption(id: "other", label: "创作社区"), AppleCategoryOption(id: "live", label: "直播"),
    AppleCategoryOption(id: "novel", label: "小说"), AppleCategoryOption(id: "tavern", label: "酒馆"),
    AppleCategoryOption(id: "asmr", label: "音声")
]

private struct HomeRefresh: ViewModifier {
    let enabled: Bool
    let refresh: @MainActor () -> Void
    @ViewBuilder func body(content: Content) -> some View {
        if enabled { content.refreshable { await refresh() } }
        else { content }
    }
}

@MainActor private struct HomeSiteGroups: View {
    @EnvironmentObject private var displayOrder: SiteDisplayOrder
    let session: ProgressSession
    let library: SourceLibrary
    let interests: [String]
    let locale: String
    let incognito: Bool
    let revision: Int
    let tr: (String) -> String
    let history: (String) -> Void
    let search: (String) -> Void
    let references: (String, [InstalledSite]) -> Void
    let capabilities: ([InstalledSite]) -> Void
    let open: (InstalledSite) -> Void
    @State private var sites: [InstalledSite] = []
    @State private var failed = false
    @State private var attempt = 0
    @State private var dimension = "all"
    @State private var media = "all"
    @State private var order: [String] = []
    @State private var saving = false
    @State private var expanded = Set<String>()
    @State private var hidden = Set<String>()
    @Environment(\.dataSavingMode) private var savingMode
    private var dataSaver: Bool { !savingMode.showsHomeFeeds }
    @State private var feedRevision = 0
    @State private var optionsSite: InstalledSite?
    @StateObject private var translation = TranslationPage()

    private var categories: [AppleCategoryOption] {
        discoveryDomains(order: order, dimension: dimension, media: media).compactMap { id in
            appleCategoryOptions.first { $0.id == id }
        }
    }

    private func save(dimension: String, media: String) {
        guard !saving else { return }
        saving = true
        Task {
            defer { saving = false }
            do {
                try await session.setDiscoveryScope(dimension: dimension, media: media)
                self.dimension = dimension
                self.media = media
                failed = false
            } catch { failed = true }
        }
    }

    var body: some View {
        Section(header: Text(tr("首页兴趣"))) {
            if dataSaver {
                Text(tr(savingMode.searchOnlySources
                    ? "主页和域页仅显示站点入口；站点页不自动加载作品，只响应搜索"
                    : "主页和域页仅显示站点入口，进入站点后再加载作品"))
                    .font(.caption).foregroundStyle(.secondary)
            }
            HStack {
                TranslationControls(page: translation, tr: tr)
                Spacer()
                Button(tr("刷新")) { if !dataSaver { feedRevision += 1 }; attempt += 1 }
            }.buttonStyle(.borderless)
            Picker(tr("内容范围"), selection: Binding(get: { dimension }, set: { save(dimension: $0, media: media) })) {
                Text(tr("全部")).tag("all")
                Text(tr("二次元")).tag("twoD")
                Text(tr("三次元")).tag("threeD")
            }.pickerStyle(.menu).disabled(saving)
            Picker(tr("媒体类型"), selection: Binding(get: { media }, set: { save(dimension: dimension, media: $0) })) {
                Text(tr("全部")).tag("all")
                Text(tr("图片")).tag("image")
                Text(tr("视频")).tag("video")
                Text(tr("音频")).tag("voice")
                Text(tr("其他")).tag("other")
            }.pickerStyle(.menu).disabled(saving)
            if failed { Button(tr("站点加载失败，请重试")) { attempt += 1 } }
            ForEach(categories) { option in
                let rows = displayOrder.ordered(sites.filter { $0.isBrowsableSite && $0.category == option.id })
                let catalogs = displayOrder.ordered(sites.filter { $0.offersReference(in: option.id) })
                if (!rows.isEmpty || !catalogs.isEmpty) && (interests.isEmpty || interests.contains(option.id)) {
                    DisclosureGroup(isExpanded: Binding(get: { expanded.contains(option.id) }, set: { yes in
                        update {
                            expanded = Set(try await session.setHomeDomain(option.id, expanded: yes))
                        }
                    })) {
                        Button(tr("搜索")) { search(option.id) }
                            .accessibilityIdentifier("domain-search:" + option.id)
                        Button(tr("浏览历史")) { history(option.id) }
                            .accessibilityIdentifier("domain-history:" + option.id)
                        if !catalogs.isEmpty {
                            Button(tr("搜索作品资料")) { references(option.id, catalogs) }
                                .accessibilityIdentifier("domain-references:" + option.id)
                        }
                        if let first = rows.first, rows.count > 1 {
                            Menu(tr("选择展示站点")) {
                                ForEach(rows) { site in
                                    Button(site.name ?? site.key) {
                                        guard site.key != first.key else { return }
                                        update {
                                            try await session.moveSite(library, key: site.key, anchor: first.key, after: false)
                                            displayOrder.clear()
                                            NotificationCenter.default.post(name: .parkSiteOrderChanged, object: nil)
                                        }
                                    }
                                    .accessibilityIdentifier("featured-site:" + site.key)
                                }
                            }
                            .accessibilityIdentifier("choose-featured-site:" + option.id)
                        }
                    } label: { Text(tr(option.label)).font(.headline) }
                    ForEach(rows.prefix(expanded.contains(option.id) ? rows.count : 1)) { site in
                        VStack(alignment: .leading, spacing: 10) {
                            Button { open(site) } label: {
                                HStack {
                                    Text(site.name ?? site.key).font(.headline)
                                    Spacer()
                                    Image(systemName: "chevron.forward").font(.caption)
                                }.contentShape(Rectangle())
                            }.contextMenu {
                                Button(tr("站点设置")) { optionsSite = site }
                                visibilityButton(site)
                            }
                            if !dataSaver && !hidden.contains(site.key) && site.entryFeed != nil {
                                HomeFeedPreview(session: session, library: library, site: site, locale: locale,
                                                incognito: incognito, tr: tr, translation: translation, revision: feedRevision)
                            }
                        }
                        .buttonStyle(.borderless)
                    }
                }
            }
        }.onChange(of: revision) { _ in
            if !dataSaver { feedRevision += 1 }
            attempt += 1
        }.onReceive(NotificationCenter.default.publisher(for: .parkSiteOrderChanged)) { _ in
            attempt += 1
        }.onReceive(NotificationCenter.default.publisher(for: .parkHomeSiteVisibilityChanged)) { _ in
            attempt += 1
        }.task(id: attempt) {
            do {
                let settings = try await session.privacySettings()
                let values = try await session.installedSites(library)
                try Task.checkCancellation()
                dimension = settings.homeDimension ?? "all"
                media = settings.homeMedia ?? "all"
                order = settings.domainOrder ?? []
                expanded = Set(settings.homeExpandedDomains ?? [])
                hidden = Set(settings.homeHiddenSources ?? [])
                sites = values
                capabilities(values)
                failed = false
            } catch { if !Task.isCancelled { failed = true } }
        }.sheet(item: $optionsSite) { site in
            SiteSettingsPage(session: session, library: library, site: site, locale: locale, tr: tr,
                             changed: { attempt += 1 }, signedIn: { optionsSite = nil })
        }
    }

    private func visibilityButton(_ site: InstalledSite) -> some View {
        Toggle(tr("显示该站点的作品并自动加载"), isOn: Binding(get: { !hidden.contains(site.key) }, set: { visible in
            update { hidden = Set(try await session.setHomeSite(site.key, visible: visible)) }
        }))
    }

    private func update(_ change: @escaping () async throws -> Void) {
        guard !saving else { return }
        saving = true
        Task {
            defer { saving = false }
            do { try await change(); failed = false } catch { failed = true }
        }
    }
}

@MainActor private struct HomeFeedPreview: View {
    let session: ProgressSession
    let library: SourceLibrary
    let site: InstalledSite
    let locale: String
    let incognito: Bool
    let tr: (String) -> String
    @ObservedObject var translation: TranslationPage
    let revision: Int
    @StateObject private var prompt = SitePrompt()
    @State private var works: [SiteWork] = []
    @State private var selected: SiteWork?
    @State private var failed = false
    @State private var retry = 0
    @State private var manualRetry = false
    @State private var loading = true
    @State private var loadingMore = false
    @State private var hasNext = false
    @State private var cursor: String?
    @State private var pageNumber = 1
    @State private var appendRevision = 0
    @State private var loadedRevision: Int?
    @State private var seenIDs = Set<String>()
    @State private var emptyPages = 0
    @State private var paused = false
    @State private var cursorHistory = Set<String>()
    @Environment(\.sizeCategory) private var textSize

    private var placeholder: String {
        switch site.mediaType {
        case "voice": return "headphones"
        case "video": return "film"
        case "game": return "gamecontroller"
        case "post", "article": return "doc.text"
        default: return "book.closed"
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            if loading { ProgressView() }
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(alignment: .top, spacing: 12) {
                    ForEach(works) { work in
                        Button { selected = work } label: {
                            VStack(alignment: .leading, spacing: 6) {
                                ShelfCover(session: session, source: site.key, address: work.cover ?? "", placeholder: placeholder)
                                    .frame(height: 140).background(Color.secondary.opacity(0.08))
                                    .clipShape(RoundedRectangle(cornerRadius: 8))
                                RemoteText(original: work.title, dictionary: nil, session: session, library: library, locale: locale, page: translation)
                                    .font(.subheadline).lineLimit(3).multilineTextAlignment(.leading)
                            }.frame(width: textSize.isAccessibilityCategory ? 188 : 108)
                        }.buttonStyle(.plain).disabled(!site.detail)
                    }
                    // Keep the continuation trigger at the end of the horizontal
                    // shelf.  An onAppear outside this scroll view fires while the
                    // shelf is merely mounted and can request every page at once.
                    if !failed {
                        ParkAutoLoadFooter(hasNext: hasNext, loading: loadingMore, paused: paused,
                                           error: nil, totalLoaded: works.count, tr: tr) {
                            guard hasNext, !loadingMore else { return }
                            appendRevision += 1
                        }
                        .frame(width: 132)
                    }
                }
            }
            if failed {
                Text(tr("加载失败"))
                Button(tr("重试")) {
                    manualRetry = true
                    appendRevision = 0
                    retry += 1
                }
            }
        }.task(id: "\(revision)/\(retry)/\(appendRevision)") {
            let append = appendRevision > 0 && loadedRevision == revision
            let identity = "\(site.key)|\(site.entryFeed?.key ?? "")|\(locale)"
            if incognito { HomePreviewCache.clear(site: site.key) }
            if append {
                guard hasNext, !loadingMore else { return }
                loadingMore = true
            } else {
                failed = false
                loading = true
                if !incognito, let cached = HomePreviewCache.load(site: site.key, identity: identity) {
                    works = cached
                    seenIDs = Set(cached.map(\.id))
                } else {
                    works = []
                    seenIDs.removeAll()
                }
                loadedRevision = revision
                pageNumber = 1
                cursor = nil
                hasNext = false
                paused = false
                emptyPages = 0
                cursorHistory.removeAll()
            }
            defer {
                if !Task.isCancelled {
                    loading = false
                    loadingMore = false
                }
            }
            do {
                func fetch(_ ticket: ManualRead?) async throws -> SiteWorkPage {
                    try await session.sitePage(library, site: site, keyword: "", page: append ? pageNumber + 1 : 1, cursor: append ? cursor : nil, confirmation: ticket)
                }
                // Automatic previews should not open verification sheets while scrolling.
                let page: SiteWorkPage
                if manualRetry {
                    manualRetry = false
                    page = try await prompt.perform(fetch)
                } else {
                    page = try await fetch(nil)
                }
                try Task.checkCancellation()
                let incoming = (page.items + page.sections.flatMap(\.items))
                    .filter { seenIDs.insert($0.id).inserted }
                if append {
                    works.append(contentsOf: incoming)
                    pageNumber += 1
                } else {
                    seenIDs.removeAll()
                    seenIDs.formUnion(incoming.map(\.id))
                    if !incoming.isEmpty { works = incoming }
                    pageNumber = 1
                }
                if let nextCursor = page.cursor, cursorHistory.contains(nextCursor) {
                    paused = true
                    hasNext = false
                } else {
                    if let nextCursor = page.cursor { cursorHistory.insert(nextCursor) }
                    emptyPages = incoming.isEmpty ? emptyPages + 1 : 0
                    paused = emptyPages >= 3
                    cursor = page.cursor
                    hasNext = page.hasNext && !paused
                    if !incognito, !works.isEmpty {
                        HomePreviewCache.save(works: Array(works.prefix(40)), site: site.key, identity: identity)
                    }
                }
            } catch {
                if !Task.isCancelled {
                    // A safe snapshot remains readable while the refresh can be retried.
                    failed = true
                }
            }
        }.siteConfirmation(prompt, tr: tr)
        .sheet(item: $selected) { work in
            SiteDetails(session: session, library: library, site: site, workId: work.id, preview: work, locale: locale,
                        incognito: incognito, tr: tr, close: { selected = nil })
            #if os(macOS)
            .frame(minWidth: 440, minHeight: 360)
            #endif
        }
    }
}

private struct HomePreviewCacheEntry: Codable {
    let id: String
    let title: String
    let cover: String?
    let coverAspect: Double?
    let mediaKind: String?
    let badge: String?
    let badgeColor: String?
    let uploaded: String?
}

private struct HomePreviewCacheRecord: Codable {
    let savedAt: Date
    let identity: String
    let items: [HomePreviewCacheEntry]
}

private enum HomePreviewCache {
    private static let prefix = "hentai-park.home-preview."

    private static func key(_ site: String) -> String {
        prefix + site.addingPercentEncoding(withAllowedCharacters: .alphanumerics)!
    }

    static func clear(site: String) { UserDefaults.standard.removeObject(forKey: key(site)) }

    static func load(site: String, identity: String) -> [SiteWork]? {
        guard let data = UserDefaults.standard.data(forKey: key(site)),
              let record = try? JSONDecoder().decode(HomePreviewCacheRecord.self, from: data),
              record.identity == identity,
              Date().timeIntervalSince(record.savedAt) <= 15 * 60 else { return nil }
        return record.items.prefix(40).compactMap { entry in
            var object: [String: Any] = ["id": entry.id, "title": entry.title]
            if let cover = entry.cover { object["cover"] = cover }
            if let aspect = entry.coverAspect { object["coverAspect"] = aspect }
            if let media = entry.mediaKind { object["mediaKind"] = media }
            if let badge = entry.badge { object["badge"] = badge }
            if let color = entry.badgeColor { object["badgeColor"] = color }
            if let uploaded = entry.uploaded { object["uploaded"] = uploaded }
            guard JSONSerialization.isValidJSONObject(object),
                  let data = try? JSONSerialization.data(withJSONObject: object),
                  let work = try? JSONDecoder().decode(SiteWork.self, from: data) else { return nil }
            return work
        }
    }

    static func save(works: [SiteWork], site: String, identity: String) {
        let items = works.prefix(40).map {
            HomePreviewCacheEntry(id: $0.id, title: $0.title, cover: $0.cover,
                coverAspect: $0.coverAspect, mediaKind: $0.mediaKind, badge: $0.badge,
                badgeColor: $0.badgeColor, uploaded: $0.uploaded)
        }
        guard let data = try? JSONEncoder().encode(HomePreviewCacheRecord(savedAt: Date(), identity: identity, items: items)) else { return }
        UserDefaults.standard.set(data, forKey: key(site))
    }
}

private struct MissingRestoredSite:Identifiable {
    let source:RestoredSource
    var id:String {source.key}
}

@MainActor private struct RestoredSiteReviewPage:View {
    let item:MissingRestoredSite
    let session:ProgressSession
    let tr:(String)->String
    let close:()->Void
    let resolved:()->Void
    @State private var candidate:BundledRestoreCandidate?
    @State private var review:BundledRestoreReview?
    @State private var loading=true
    @State private var busy=false
    @State private var failed=false
    @State private var confirm=false
    @State private var attempt=0
    @State private var checking:Task<Void,Never>?

    var body:some View {
        VStack(alignment:.leading,spacing:12) {
            HStack{Text(tr("内置站点")).font(.headline);Spacer();Button(tr("返回"),action:close)}
            Text(verbatim:item.id).font(.caption).textSelection(.enabled)
            ScrollView {VStack(alignment:.leading,spacing:10) {
                if loading {ProgressView()}
                else if let review {reviewFields(review)}
                else if let candidate {
                    Text(verbatim:candidate.name).font(.title3)
                    Text(tr("版本")+" · "+candidate.version)
                    Text(tr("只在隔离环境中运行内置插件的注册代码；不会安装插件或访问备份中的网址。")).font(.caption)
                    Button(tr("检查内置插件")){inspect(candidate)}
                } else if !failed {Text(tr("站点未安装"))}
                if failed {
                    Text(tr("操作失败，请重试"))
                    if candidate == nil && review == nil { Button(tr("重试")){attempt += 1} }
                }
                if busy {ProgressView()}
            }.frame(maxWidth:.infinity,alignment:.leading)}
            Button(tr("跳过"),action:resolved)
        }.padding().disabled(busy)
        .interactiveDismissDisabled(busy)
        .task(id:attempt){await previewIndex()}
        .onDisappear{checking?.cancel()}
        .confirmationDialog(tr("安装站点「{value0}」？").replacingOccurrences(of:"{value0}",with:item.id),
            isPresented:$confirm,titleVisibility:.visible) {
            if let review {Button(tr("信任并安装")){install(review)}}
            Button(tr("取消"),role:.cancel){}
        }
    }
    @ViewBuilder private func reviewFields(_ grant:BundledRestoreReview)->some View {
        Text(verbatim:grant.name).font(.title3)
        Text(tr("版本")+" · "+grant.version)
        Text(tr("声明的域名")).font(.headline)
        ForEach(grant.domains,id:\.self){Text(verbatim:$0)}
        Text(verbatim:"SHA-256: "+grant.sha256).font(.caption).textSelection(.enabled)
        Button(tr("安装")){confirm=true}
    }
    private func previewIndex() async {
        candidate=nil;review=nil;failed=false;loading=true
        defer{if !Task.isCancelled{loading=false}}
        do {
            guard let library=InstalledSources.library else{throw SiteReadError.malformed}
            let found=try await session.bundledRestoreCandidate(item.source,library:library)
            try Task.checkCancellation()
            guard found==nil || found?.key==item.id else{throw SiteReadError.malformed}
            candidate=found
        }catch{if !Task.isCancelled{failed=true}}
    }
    private func inspect(_ source:BundledRestoreCandidate) {
        guard !busy,source.key==item.id else{return}
        busy=true;failed=false
        checking=Task{
            defer{if !Task.isCancelled{busy=false}}
            do{
                let result=try await session.inspectBundledRestore(source)
                try Task.checkCancellation()
                guard result.key==item.id else{throw SiteReadError.malformed}
                review=result
            }catch{if !Task.isCancelled{failed=true}}
        }
    }
    private func install(_ grant:BundledRestoreReview) {
        guard !busy,grant.key==item.id else{return}
        busy=true;failed=false
        checking=Task{
            defer{if !Task.isCancelled{busy=false}}
            do{
                try await session.installBundledRestore(grant)
                try Task.checkCancellation();resolved()
            }catch{if !Task.isCancelled{review=nil;failed=true}}
        }
    }
}

@MainActor private struct AppleBackupSettings: View {
    let session: ProgressSession
    let tr: (String) -> String
    let didRestore: () async -> Void
    @EnvironmentObject private var downloads: DownloadQueue
    @State private var open = false
    @State private var creating = false
    @State private var picking = false
    @State private var selectedBackup: URL?
    @State private var retryBackup: URL?
    @State private var restored = false
    @State private var missingSites = [MissingRestoredSite]()
    @State private var reviewingSite:MissingRestoredSite?
    @State private var removing: URL?
    @State private var files: [URL] = []
    @State private var hours = 24
    @State private var copies = 3
    @State private var library = true
    @State private var settings = true
    @State private var sources = true
    @State private var credentials = false
    @State private var encrypt = true
    @State private var password = ""
    @State private var confirmation = ""
    @State private var message: String?
    @State private var busy = false
    @State private var failed = false

    private func restore(_ url: URL, password: String?) {
        guard !busy else { return }
        busy = true; failed = false; message = nil; restored = false; retryBackup = nil; missingSites = []; reviewingSite=nil
        Task {
            defer { busy = false }
            do {
                guard let siteLibrary = InstalledSources.library else { throw SiteReadError.malformed }
                let missing = try await session.restoreBackup(from: url, library: siteLibrary, password: password)
                var keys=Set<String>()
                missingSites=missing.filter{!$0.key.isEmpty && keys.insert($0.key).inserted}
                    .sorted{$0.key<$1.key}.map{MissingRestoredSite(source:$0)}
            } catch StorageError.InvalidBackup {
                message = "密码或本机密钥不匹配，或备份文件无效。"
                retryBackup = url
                return
            } catch {
                failed = true; retryBackup = url
                return
            }
            // 导入已提交，不因后续刷新失败而提示再次导入同一文件。
            restored = true
            downloads.refresh()
            await didRestore()
            do { try await refresh() } catch { failed = true }
        }
    }

    private func refresh() async throws {
        let prefs = try await session.backupPreferences()
        hours = prefs.autoBackupHours ?? 24
        copies = prefs.autoBackupKeep ?? 3
        files = try await session.localBackups()
    }
    private func change(_ operation: @escaping () async throws -> Void) {
        guard !busy else { return }
        busy = true
        failed = false
        message = nil
        Task {
            defer { busy = false }
            do { try await operation(); try await refresh() }
            catch StorageError.InvalidBackup { message = "密码或本机密钥不匹配，或备份文件无效。" }
            catch { failed = true }
        }
    }

    var body: some View {
        Section { Button(tr("备份与恢复")) {
            restored = false; failed = false; message = nil; retryBackup = nil; missingSites = []; reviewingSite=nil; open = true
        } }
            .sheet(isPresented: $open) {
                VStack(alignment: .leading) {
                    HStack {
                        Text(tr("备份与恢复")).font(.headline)
                        Spacer()
                        Button(tr("完成")) { open = false }.disabled(busy)
                    }.padding()
                    List {
                        Button(tr("创建备份")) {
                            library = true; settings = true; sources = true; credentials = false
                            encrypt = true; password = ""; confirmation = ""
                            creating = true
                        }.accessibilityIdentifier("backup-create")
                        Button(tr("从文件恢复")) { picking = true }
                            .accessibilityIdentifier("backup-import")
                        Text(tr("新自动备份使用本机密钥加密，仅可在本机恢复。")).font(.footnote)
                        if let url = retryBackup {
                            Button(tr("重试")) { selectedBackup = url }
                                .accessibilityIdentifier("backup-restore-retry")
                        }
                        if restored { Text(tr("恢复完成")).accessibilityIdentifier("backup-restored") }
                        if !missingSites.isEmpty {
                            Section(header: Text(tr("未安装站点的设置已保留，安装后自动恢复"))) {
                                ForEach(missingSites) { item in
                                    Button { reviewingSite=item } label:{
                                        HStack {Text(verbatim:item.id);Spacer();Text(tr("查看"))}
                                    }.accessibilityIdentifier("backup-review-"+item.id)
                                }
                            }
                        }
                        Section {
                            Picker(tr("自动备份"), selection: Binding(get: { hours }, set: { value in
                                change { try await session.updateBackupInterval(value) }
                            })) {
                                ForEach([0, 12, 24, 72, 168], id: \.self) { value in
                                    Text(tr([0:"关闭", 12:"每 12 小时", 24:"每天", 72:"每 3 天", 168:"每周"][value]!)).tag(value)
                                }
                            }.pickerStyle(.menu)
                            Picker(tr("保留份数"), selection: Binding(get: { copies }, set: { value in
                                change { try await session.updateBackupRetention(value) }
                            })) {
                                ForEach([1, 2, 3, 5, 10], id: \.self) { Text(String($0)).tag($0) }
                            }.pickerStyle(.menu)
                        }
                        Section(header: Text(tr("本机备份"))) {
                            ForEach(files, id: \.self) { url in
                                VStack(alignment: .leading) {
                                    Text(url.lastPathComponent).textSelection(.enabled)
                                    HStack {
                                        FileShareButton(url: url, label: tr("分享"))
                                        Button(tr("从此备份恢复")) { selectedBackup = url }
                                            .accessibilityIdentifier("backup-restore-" + url.lastPathComponent)
                                        Button(tr("删除"), role: .destructive) { removing = url }
                                            .accessibilityIdentifier("backup-delete-" + url.lastPathComponent)
                                    }.buttonStyle(.borderless)
                                }
                            }
                        }
                    }.disabled(busy)
                    if busy { ProgressView().padding(.horizontal) }
                    if failed { Text(tr("操作失败，请重试")).padding(.horizontal) }
                    if let message { Text(tr(message)).padding(.horizontal) }
                }
                #if os(macOS)
                .frame(minWidth: 420, minHeight: 340)
                #endif
                .interactiveDismissDisabled(busy)
                .sheet(item:$reviewingSite){item in
                    RestoredSiteReviewPage(item:item,session:session,tr:tr,close:{reviewingSite=nil},
                      resolved:{missingSites.removeAll{$0.id==item.id};reviewingSite=nil}).id(item.id)
                }
                .task { do { try await refresh() } catch { failed = true } }
                .fileImporter(isPresented: $picking, allowedContentTypes: [UTType(filenameExtension: "parkbak") ?? .data]) { result in
                    switch result {
                    case .success(let url): selectedBackup = url
                    case .failure(let error):
                        if (error as NSError).code != NSUserCancelledError { failed = true }
                    }
                }
                .alert(tr("删除备份？"), isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }), presenting: removing) { url in
                    Button(tr("删除"), role: .destructive) { change { try await session.deleteBackup(url) } }
                    Button(tr("取消"), role: .cancel) {}
                } message: { Text($0.lastPathComponent) }
                .sheet(isPresented: Binding(get: { selectedBackup != nil }, set: { if !$0 { selectedBackup = nil } }),
                       onDismiss: { password = "" }) {
                    VStack(alignment: .leading, spacing: 12) {
                        Text(tr("恢复备份？")).font(.headline)
                        Text(verbatim: selectedBackup?.lastPathComponent ?? "")
                        Text(tr("备份会与当前数据合并：收藏与进度保留合并规则，设置会被覆盖；如果包含登录与确认状态，也会替换对应站点的当前会话。"))
                        SecureField(tr("备份密码（本机或未加密备份留空）"), text: $password)
                        HStack {
                            Button(tr("取消"), role: .cancel) { selectedBackup = nil }
                            Spacer()
                            Button(tr("恢复")) {
                                guard let url = selectedBackup else { return }
                                selectedBackup = nil
                                restore(url, password: password.isEmpty ? nil : password)
                            }.accessibilityIdentifier("backup-restore-confirm")
                        }
                    }.padding()
                    #if os(macOS)
                    .frame(minWidth: 380, minHeight: 240)
                    #endif
                }
                .sheet(isPresented: $creating, onDismiss: { password = ""; confirmation = "" }) {
                    VStack(alignment: .leading) {
                        Text(tr("备份内容")).font(.headline)
                        ScrollView {
                            VStack(alignment: .leading, spacing: 12) {
                                Toggle(tr("书库"), isOn: $library)
                                Toggle(tr("应用设置"), isOn: $settings)
                                Toggle(tr("站点列表与站点设置"), isOn: $sources)
                                Toggle(tr("站点登录与确认状态"), isOn: $credentials).disabled(!sources)
                                if credentials { Text(tr("包括 Cookie、令牌、私有数据和敏感请求头。部分站点可能需要重新验证。")).font(.footnote) }
                                Toggle(tr("密码加密"), isOn: $encrypt).disabled(credentials)
                                if encrypt {
                                    Text(tr("请妥善保管密码，遗失后无法恢复备份。")).font(.footnote)
                                    SecureField(tr("备份密码"), text: $password)
                                    SecureField(tr("确认备份密码"), text: $confirmation)
                                    if !confirmation.isEmpty && !password.utf8.elementsEqual(confirmation.utf8) {
                                        Text(tr("两次输入的密码不一致")).foregroundColor(.red)
                                    }
                                } else {
                                    Text(tr("未加密的备份可被他人直接读取。")).foregroundColor(.red)
                                }
                            }
                        }
                        HStack {
                            Button(tr("取消"), role: .cancel) { creating = false }
                            Spacer()
                            Button(tr("创建备份")) {
                                let secret = encrypt ? password : nil
                                creating = false
                                change { try await session.createBackup(library: library, settings: settings, sources: sources,
                                                                         credentials: credentials, password: secret) }
                            }.disabled((!library && !settings && !sources) ||
                                      (encrypt && (password.isEmpty || !password.utf8.elementsEqual(confirmation.utf8))))
                                .accessibilityIdentifier("backup-create-confirm")
                        }
                    }.padding()
                    .onChange(of: sources) { if !$0 { credentials = false } }
                    .onChange(of: credentials) { if $0 { encrypt = true } }
                    #if os(macOS)
                    .frame(minWidth: 380, minHeight: 330)
                    #endif
                }
            }
    }
}

private extension Notification.Name {
    static let parkComicImageOptions = Notification.Name("park.comic.image-options.changed")
}
@MainActor private struct AppleReaderImageSettings:View {
    let session:ProgressSession
    let tr:(String)->String
    @State private var concurrency=6
    @State private var preload=4
    @State private var clean=false
    @State private var confirm=false
    @State private var busy=false
    @State private var ready=false
    @State private var failed=false
    @State private var retry=0
    private enum Change {case concurrency(Int),preload(Int),deleteRead(Bool)}
    private func save(_ change:Change) {
        guard ready,!busy else{return}
        busy=true
        Task {
            defer {busy=false}
            do{
                switch change {
                case .concurrency(let n):try await session.setReaderImageConcurrency(n);concurrency=n
                case .preload(let n):try await session.setReaderPreloadPages(n);preload=n
                case .deleteRead(let b):try await session.setDeleteAfterRead(b);clean=b
                }
                failed=false
                NotificationCenter.default.post(name:.parkComicImageOptions,object:nil)
            }catch{failed=true}
        }
    }
    var body:some View {
        Section(header:Text(tr("阅读设置"))) {
            Stepper(tr("每个站点的图片并发数")+" · "+String(concurrency),
                value:Binding(get:{concurrency},set:{save(.concurrency($0))}),in:2...12)
                .disabled(busy || !ready)
            Stepper(tr("预加载页数")+" · "+String(preload),
                value:Binding(get:{preload},set:{save(.preload($0))}),in:0...10)
                .disabled(busy || !ready)
            Toggle(tr("读完后删除"),isOn:Binding(get:{clean},set:{value in
                if value {confirm=true} else{save(.deleteRead(false))}
            })).disabled(busy || !ready)
            Text(tr("章节被标记为已读后删除它的下载（本地导入的作品除外）")).font(.caption)
            if failed {Button(tr("重试")){retry += 1}}
        }.confirmationDialog(tr("读完后删除"),isPresented:$confirm,titleVisibility:.visible) {
            Button(tr("读完后删除"),role:.destructive){save(.deleteRead(true))}
            Button(tr("取消"),role:.cancel){}
        }message:{Text(tr("章节被标记为已读后删除它的下载（本地导入的作品除外）"))}
        .onReceive(NotificationCenter.default.publisher(for:.parkComicImageOptions)){_ in retry += 1}
        .task(id:retry){
            do{let opt=try await session.readerImageOptions();try Task.checkCancellation()
                concurrency=opt.concurrency;preload=opt.preload;clean=opt.deleteAfterRead;ready=true;failed=false
            }catch{if !Task.isCancelled{failed=true}}
        }
    }
}

@MainActor private struct AppleStorageSettings: View {
    let session: ProgressSession
    let tr: (String) -> String
    @EnvironmentObject private var downloads: DownloadQueue
    @State private var confirming = false
    @State private var choosingSite = false
    @State private var sites: [ProgressSession.ManagedSite] = []
    @State private var chosen = ""
    @State private var busy = false
    @State private var feedback = ""

    private func perform(_ operation: @escaping () async throws -> String) {
        guard !busy else { return }
        busy = true
        feedback = ""
        Task {
            defer { busy = false }
            do { feedback = try await operation() }
            catch { feedback = tr("保存失败，请重试") }
        }
    }

    var body: some View {
        Section(header: Text(tr("存储空间"))) {
            ForEach([true, false], id: \.self) { home in
                Button(tr(home ? "主页数据缓存" : "媒体缓存")) {
                    perform {
                        try await session.clearCache(home: home)
                        return tr("缓存已清除")
                    }
                }
            }
            Button(tr("删除已读章节的下载")) { confirming = true }
                .alert(tr("删除已读章节的下载"), isPresented: $confirming) {
                    Button(tr("取消"), role: .cancel) {}
                    Button(tr("删除"), role: .destructive) {
                        perform {
                            let count = try await downloads.removeRead(fallback: session)
                            return tr("已删除 {value0} 个章节").replacingOccurrences(of: "{value0}", with: String(count))
                        }
                    }
                } message: { Text(tr("只删除标记为已读的漫画章节，本地导入不受影响")) }
            Button(tr("清除某个站点的 Cookie")) {
                perform {
                    guard let library = InstalledSources.library else { throw SiteReadError.malformed }
                    sites = try await session.managedSites(library)
                    chosen = ""
                    choosingSite = true
                    return ""
                }
            }
            .sheet(isPresented: $choosingSite) {
                VStack(alignment: .leading, spacing: 12) {
                    Text(tr("清除哪个站点的 Cookie？")).font(.headline)
                    Picker(tr("站点"), selection: $chosen) {
                        Text(verbatim: "—").tag("")
                        ForEach(sites) { site in Text(site.name).tag(site.id) }
                    }.pickerStyle(.menu)
                    HStack {
                        Button(tr("取消")) { choosingSite = false }
                        Button(tr("清除"), role: .destructive) {
                            let selected = sites.first { $0.id == chosen }
                            guard let selected, let library = InstalledSources.library else { return }
                            choosingSite = false
                            perform {
                                try await session.clearCookies(library, source: selected.id)
                                return tr("已清除 {value0} 的 Cookie").replacingOccurrences(of: "{value0}", with: selected.name)
                            }
                        }.disabled(chosen.isEmpty)
                    }
                }.padding()
            }
            if !feedback.isEmpty { Text(feedback) }
        }.disabled(busy)
    }
}

private struct AppleSettingsForm<Content: View>: View {
    @ViewBuilder let content: () -> Content

    var body: some View {
        #if os(macOS)
        ScrollView {
            Form(content: content).frame(maxWidth: .infinity, alignment: .leading).padding()
        }
        #else
        Form(content: content)
        #endif
    }
}

@MainActor private struct AppleSettingsPanel: View {
    @ObservedObject var access: LibraryAccess
    let session: ProgressSession?
    let scheduledBackupFailed: Bool
    let back: () -> Void
    private let allCategories = Set(appleCategoryOptions.map { $0.id })
    private var categories: Set<String> {
        guard let saved = access.privacy?.homeCategories, !saved.isEmpty else { return allCategories }
        return Set(saved)
    }
    @State private var editProxy = false
    @State private var dictionaries = false
    @State private var searchTranslationSettings=false
    @State private var shortVideoSettings = false
    @State private var runtimeLog = false
    @State private var subscriptionSettings = false
    @State private var proxy = ""
    @State private var invalidProxy = false
    #if os(macOS)
    @State private var displaySettingsFailed = false
    #endif

    private let accents: [(UInt32,String)] = [
        (0xFFC96442,"陶土"),(0xFFB8862F,"琥珀"),(0xFF5F8A62,"青苔"),(0xFF4F6FB8,"靛蓝"),(0xFF8A5C9E,"梅紫"),(0xFFC25878,"樱粉")
    ]


    var body: some View {
        AppleSettingsForm {
            HStack {
                Button(access.tr("返回"), action: back)
                Text(access.tr("应用设置")).font(.headline)
            }
            Section(header: Text(access.tr("外观"))) {
                Picker(access.tr("主题"), selection: Binding(get: { access.privacy?.themeMode ?? 0 }, set: { mode in
                    Task { await access.updatePreference("themeMode", json: String(mode)) }
                })) {
                    Text(access.tr("跟随系统")).tag(0); Text(access.tr("浅色")).tag(1); Text(access.tr("深色")).tag(2)
                }.pickerStyle(.menu).accessibilityIdentifier("settings-theme")
                Picker(access.tr("强调色"), selection: Binding(get: { access.privacy?.seedColor }, set: { selected in
                    if let selected { Task { await access.updatePreference("seedColor", json: String(selected)) } }
                })) {
                    if access.privacy?.seedColor == nil { Text(access.tr("跟随系统")).tag(UInt32?.none) }
                    if let saved = access.privacy?.seedColor, !accents.contains(where: { $0.0 == saved }) {
                        Text(access.tr("当前")).tag(Optional(saved))
                    }
                    ForEach(accents, id: \.0) { color, name in
                        Label { Text(access.tr(name)) } icon: { Circle().fill(Color(parkRGB: color)).frame(width: 12,height: 12) }
                            .tag(Optional(color))
                    }
                }.pickerStyle(.menu).accessibilityIdentifier("settings-accent")
            }
            #if os(macOS)
            Section {
                Button(access.tr("屏幕刷新率")) {
                    guard let panel = FileManager.default.urls(for: .preferencePanesDirectory, in: .systemDomainMask).first else {
                        displaySettingsFailed = true
                        return
                    }
                    displaySettingsFailed = !NSWorkspace.shared.open(panel.appendingPathComponent("Displays.prefPane"))
                }
                if displaySettingsFailed { Text(access.tr("无法打开链接")) }
            }
            #endif
            Section(header: Text(access.tr("隐私与安全"))) {
                Toggle(access.tr("模糊封面"), isOn: Binding(
                    get: { access.privacy?.blurCovers == true },
                    set: { value in Task { await access.updatePrivacy("blurCovers", enabled: value) } }
                ))
                Toggle(access.tr("安全屏幕"), isOn: Binding(
                    get: { access.privacy?.secureScreen == true },
                    set: { value in Task { await access.updatePrivacy("secureScreen", enabled: value) } }
                ))
                Toggle(access.tr("应用锁"), isOn: Binding(
                    get: { access.privacy?.appLock == true },
                    set: { value in Task { await access.updatePrivacy("appLock", enabled: value) } }
                ))
                if access.privacy?.appLock == true {
                    Picker(access.tr("离开多久后重新锁定"), selection: Binding(
                        get: { access.privacy?.appLockAfter ?? 0 },
                        set: { seconds in Task { await access.updatePreference("appLockAfter", json: String(seconds)) } }
                    )) {
                        Text(access.tr("立即")).tag(0)
                        Text(access.tr("1 分钟")).tag(60)
                        Text(access.tr("5 分钟")).tag(300)
                        Text(access.tr("15 分钟")).tag(900)
                    }.pickerStyle(.menu)
                }
                Toggle(access.tr("订阅通知"), isOn: Binding(
                    get: { access.privacy?.subscriptionNotifications == true },
                    set: { value in Task { await access.updatePrivacy("subscriptionNotifications", enabled: value) } }
                ))
                Toggle(access.tr("通知显示预览"), isOn: Binding(
                    get: { access.privacy?.subscriptionNotificationPreview == true },
                    set: { value in Task { await access.updatePrivacy("subscriptionNotificationPreview", enabled: value) } }
                ))
            }
            if session != nil {
                Section(header: Text(access.tr("订阅与通知"))) {
                    Button(access.tr("订阅与通知设置")) { subscriptionSettings = true }
                }
            }
            Section(header: Text(access.tr("网络"))) {
                Picker(access.tr("省流量模式"), selection: Binding(
                    get: { access.privacy?.savingMode ?? .off },
                    set: { (mode: DataSavingMode) in
                        Task { await access.updatePreference("dataSavingMode", json: "\"\(mode.rawValue)\"") }
                    })) {
                    Text(access.tr("关闭")).tag(DataSavingMode.off)
                    Text(access.tr("普通省流")).tag(DataSavingMode.standard)
                    Text(access.tr("超级省流")).tag(DataSavingMode.searchOnly)
                }.pickerStyle(.menu).disabled(access.busy)
                Button(access.tr("HTTP 代理")) {
                    proxy = access.privacy?.proxy ?? ""
                    invalidProxy = false
                    editProxy = true
                }
                let stored = access.privacy?.proxy ?? ""
                Text(stored.isEmpty ? access.tr("未设置（使用系统网络 / VPN）") :
                    ProgressSession.proxySummary(stored) ?? access.tr("代理地址格式无效，请填写主机:端口")).font(.caption)
            }
            if let session {
                AppleReaderImageSettings(session:session,tr:access.tr)
                AppleStorageSettings(session: session, tr: access.tr)
                AppleBackupSettings(session: session, tr: access.tr) { await access.load(afterRestore: true) }
                if scheduledBackupFailed { Text(access.tr("导出失败，请重试")) }
            }
            Section(header: Text(access.tr("语言"))) {
                Picker(access.tr("界面语言"), selection: Binding(
                    get: { access.privacy?.language.flatMap { $0 == "system" ? nil : $0 } ?? "" },
                    set: { value in
                        guard let encoded = try? JSONEncoder().encode(value) else { return }
                        Task { await access.updatePreference("language", json: String(decoding: encoded, as: UTF8.self)) }
                    }
                )) {
                    Text(access.tr("跟随系统")).tag("")
                    Text("简体中文").tag("zh-Hans")
                    Text("繁體中文").tag("zh-Hant")
                    Text("English").tag("en")
                    Text("日本語").tag("ja")
                    Text("한국어").tag("ko")
                    Text("Español").tag("es")
                    Text("Русский").tag("ru")
                    Text("العربية").tag("ar")
                }.pickerStyle(.menu).accessibilityIdentifier("settings-language")
            }
            if session != nil, InstalledSources.library != nil {
                Section(header: Text(access.tr("内容翻译"))) {
                    Button(access.tr("目标语言")){searchTranslationSettings=true}
                    Toggle(access.tr("自动翻译可见内容"), isOn: Binding(get: { access.privacy?.autoTranslateContent == true }, set: { active in
                        Task { await access.updatePreference("autoTranslateContent", json: String(active)) }
                    }))
                    Text(access.tr("翻译时，所选标题、简介、标签、评论、正文、字幕、弹幕及搜索词会发送给 Google 翻译。已命中当前语言词包的内容不发送；账号凭据、Cookie 和阅读记录不作为翻译数据发送。")).font(.caption)
                }
                Section(header: Text(access.tr("官方标签翻译包"))) {
                    Button(access.tr("翻译包管理")) { dictionaries = true }
                }
                Section(header: Text(access.tr("短视频"))) {
                    Button(access.tr("短视频设置")) { shortVideoSettings = true }
                }
            }
            if session != nil {
                Section(header: Text(access.tr("关于"))) {
                    Button(access.tr("运行日志")) { runtimeLog = true }.accessibilityIdentifier("settings-runtime-log")
                }
            }
            Section(header: Text(access.tr("首页兴趣"))) {
                ForEach(appleCategoryOptions) { option in
                    Toggle(access.tr(option.label), isOn: Binding(
                        get: { categories.contains(option.id) },
                        set: { enabled in
                            var selected = categories
                            if enabled { selected.insert(option.id) }
                            else { selected.remove(option.id) }
                            guard !selected.isEmpty,
                                  let data = try? JSONEncoder().encode(selected == allCategories ? [] : selected.sorted()) else { return }
                            Task { await access.updatePreference("homeCategories", json: String(decoding: data, as: UTF8.self)) }
                        }
                    )).disabled(categories.count == 1 && categories.contains(option.id))
                }
            }
            if access.failed { Text(access.tr("保存失败，请重试")) }
        }
        .disabled(access.busy)
        .sheet(isPresented: $subscriptionSettings) {
            if let session {
                SubscriptionPage(session: session, locale: access.locale, incognito: access.privacy?.incognito == true,
                    tr: access.tr, back: { subscriptionSettings = false }, fromSettings: true)
                #if os(macOS)
                .frame(minWidth: 460, minHeight: 390)
                #endif
            }
        }
        .sheet(isPresented:$searchTranslationSettings){
          if let session{SearchTranslationPanel(session:session,library:nil,original:nil,tr:access.tr,close:{searchTranslationSettings=false},accepted:{_ in})}
        }
        .sheet(isPresented: $dictionaries) {
            if let session, let library = InstalledSources.library {
                AppleTagPacks(session: session, library: library, initialLocale: access.locale, tr: access.tr)
            }
        }
        .sheet(isPresented: $shortVideoSettings) {
            if let session { ShortVideoSettings(session: session, tr: access.tr, close: { shortVideoSettings = false }) }
        }
        .sheet(isPresented: $runtimeLog) {
            if let session { AppleRuntimeLogPage(session: session, tr: access.tr) }
        }
        .sheet(isPresented: $editProxy) {
            VStack(alignment: .leading, spacing: 12) {
                Text(access.tr("HTTP 代理")).font(.headline)
                TextField(access.tr("填写代理主机:端口，留空表示不使用"), text: $proxy)
                    .accessibilityIdentifier("proxy-address")
                    .textFieldStyle(.roundedBorder).onChange(of: proxy) { _ in invalidProxy = false }
                if invalidProxy { Text(access.tr("代理地址格式无效，请填写主机:端口")) }
                if access.failed { Text(access.tr("保存失败，请重试")) }
                HStack {
                    Button(access.tr("取消")) { editProxy = false }
                    Button(access.tr("保存")) {
                        let value = proxy.trimmingCharacters(in: .whitespacesAndNewlines)
                        guard value.isEmpty || ProgressSession.proxySummary(value) != nil else { invalidProxy = true; return }
                        Task {
                            guard let encoded = try? JSONEncoder().encode(value) else { return }
                            await access.updatePreference("proxy", json: String(decoding: encoded, as: UTF8.self))
                            if !access.failed { editProxy = false }
                        }
                    }
                }
            }.padding().disabled(access.busy).interactiveDismissDisabled(access.busy)
        }
    }
}

@MainActor private struct AppleOnboardingPanel: View {
    @ObservedObject var access: LibraryAccess
    let confirmingAge: Bool
    @State private var choosingInterests = false
    @State private var categories: Set<String>
    @ScaledMetric(relativeTo: .body) private var columnWidth: CGFloat = 162
    @ScaledMetric(relativeTo: .body) private var actionWidth: CGFloat = 360
    private var step: Int { confirmingAge ? 1 : (choosingInterests ? 3 : 2) }
    private var allSelected: Bool { categories.count == appleCategoryOptions.count }

    init(access: LibraryAccess, confirmingAge: Bool = false) {
        self.access = access
        self.confirmingAge = confirmingAge
        let all = Set(appleCategoryOptions.map(\.id))
        let saved = all.intersection(access.privacy?.homeCategories ?? [])
        _categories = State(initialValue: saved.isEmpty ? all : saved)
    }

    private func complete(_ selected: Set<String>) {
        Task {
            await access.finishOnboarding(categories: selected, secureScreen: access.privacy?.secureScreen == true,
                                          blurCovers: access.privacy?.blurCovers == true)
        }
    }

    private func privacyToggle(_ title: String, key: String, enabled: Bool) -> some View {
        Toggle(access.tr(title), isOn: Binding(
            get: { enabled },
            set: { value in Task { await access.updatePrivacy(key, enabled: value) } }
        ))
        .toggleStyle(.switch)
        .frame(minHeight: 44)
    }

    private func interests(width: CGFloat) -> some View {
        VStack(alignment: .leading, spacing: 16) {
            Text(access.tr("发现页会为这些分类放上书架。所有分类仍可在发现页顶部切换。"))
                .foregroundColor(.secondary)
            HStack(spacing: 16) {
                Button(access.tr(allSelected ? "取消全选" : "全选")) {
                    categories = allSelected ? [] : Set(appleCategoryOptions.map(\.id))
                }
                Text(access.tr("已选 {count}").replacingOccurrences(of: "{count}", with: String(categories.count)))
                    .foregroundColor(.secondary)
            }
            .frame(minHeight: 44)
            LazyVGrid(columns: [GridItem(.adaptive(minimum: min(columnWidth, max(1, width - 40))), spacing: 10)], spacing: 10) {
                ForEach(appleCategoryOptions) { option in
                    let selected = categories.contains(option.id)
                    Button {
                        if selected { categories.remove(option.id) }
                        else { categories.insert(option.id) }
                    } label: {
                        Text(access.tr(option.label))
                            .multilineTextAlignment(.center)
                            .fixedSize(horizontal: false, vertical: true)
                            .padding(.horizontal, 10).padding(.vertical, 6)
                            .frame(maxWidth: .infinity, minHeight: 44)
                            .foregroundColor(selected ? Color.accentColor : Color.primary)
                            .background(selected ? Color.accentColor.opacity(0.14) : Color.secondary.opacity(0.1),
                                        in: RoundedRectangle(cornerRadius: 12))
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(selected ? .isSelected : [])
                }
            }
        }
    }

    private func content(width: CGFloat) -> some View {
        VStack(alignment: .leading, spacing: 18) {
            let progress = access.tr("第 {value0} 步，共 {value1} 步")
                .replacingOccurrences(of: "{value0}", with: String(step))
                .replacingOccurrences(of: "{value1}", with: "3")
            ProgressView(value: Double(step), total: 3) {
                Text(progress).font(.subheadline).foregroundColor(.secondary)
            }
            Text(confirmingAge ? "HentaiPark" : access.tr(choosingInterests ? "感兴趣的分类" : "隐私偏好"))
                .font(.system(.largeTitle, design: .serif).weight(.semibold))
                .accessibilityAddTraits(.isHeader)
            if confirmingAge {
                Text(access.tr("这里的内容来自第三方站点，可能包含成人内容。继续前请确认：你已年满 18 周岁（或所在地区的法定成年年龄），并且在你所在的地区浏览此类内容是合法的。"))
                Text(access.tr("应用本身不存放内容，作品都来自你启用的站点。")).foregroundColor(.secondary)
            } else if choosingInterests {
                interests(width: width)
            } else {
                VStack(spacing: 8) {
                    privacyToggle("模糊封面", key: "blurCovers", enabled: access.privacy?.blurCovers == true)
                    Divider()
                    privacyToggle("安全屏幕", key: "secureScreen", enabled: access.privacy?.secureScreen == true)
                    Divider()
                    privacyToggle("应用锁", key: "appLock", enabled: access.privacy?.appLock == true)
                }
            }
        }
        .frame(maxWidth: 620, alignment: .leading)
        .padding(20)
        .frame(maxWidth: .infinity)
    }

    @ViewBuilder
    private var primary: some View {
        let button = Button {
            if confirmingAge { Task { await access.load(confirmAge: true) } }
            else if choosingInterests { complete(allSelected ? [] : categories) }
            else { choosingInterests = true }
        } label: {
            Text(access.tr(confirmingAge ? "我已成年，继续" : (choosingInterests ? "完成设置" : "下一步")))
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, minHeight: 32)
        }
        .buttonStyle(.borderedProminent)
        .disabled(choosingInterests && categories.isEmpty)
        #if os(macOS)
        if choosingInterests {
            button.keyboardShortcut(.defaultAction)
        } else {
            button
        }
        #else
        button
        #endif
    }

    private var secondary: some View {
        HStack(spacing: 16) {
            Button(access.tr("返回")) { choosingInterests = false }
            Spacer(minLength: 0)
            Button(access.tr("跳过")) { complete([]) }
        }
        .frame(minHeight: 44)
    }

    private func footer(width: CGFloat) -> some View {
        VStack(spacing: 8) {
            if access.failed { Text(access.tr("保存失败，请重试")).foregroundColor(.red) }
            if choosingInterests && width < actionWidth + 40 {
                secondary
                primary
            } else {
                HStack(spacing: 16) {
                    if choosingInterests { secondary } else { Spacer(minLength: 0) }
                    primary.frame(maxWidth: 280)
                }
            }
        }
        .frame(maxWidth: 620)
        .padding(.horizontal, 20).padding(.vertical, 12)
        .frame(maxWidth: .infinity)
    }

    var body: some View {
        GeometryReader { geometry in
            // Keep all actions reachable even when a short split view cannot fit the footer.
            let short = geometry.size.height < actionWidth * 0.72
            ScrollView {
                content(width: geometry.size.width)
                if short { footer(width: geometry.size.width) }
            }
            .id(step)
            .safeAreaInset(edge: .bottom, spacing: 0) {
                if !short {
                    VStack(spacing: 0) {
                        Divider()
                        footer(width: geometry.size.width)
                    }.background(.regularMaterial)
                }
            }
        }
        .disabled(access.busy)
        .environment(\.layoutDirection, access.locale == "ar" ? .rightToLeft : .leftToRight)
    }
}
