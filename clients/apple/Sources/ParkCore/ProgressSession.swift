import Foundation
#if os(macOS) || os(iOS)
import Security

// 系统备份不可迁移本机密钥。首次解锁后允许后台订阅和下载读取站点状态。
private func openPrivateStorage() throws {
    let account: [String: Any] = [
        kSecClass as String: kSecClassGenericPassword,
        kSecAttrService as String: (Bundle.main.bundleIdentifier ?? "ParkCore") + ".site-storage",
        kSecAttrAccount as String: "v1"
    ]
    var query = account
    query[kSecReturnData as String] = true
    var item: CFTypeRef?
    var status = SecItemCopyMatching(query as CFDictionary, &item)
    if status == errSecItemNotFound {
        var bytes = [UInt8](repeating: 0, count: 32)
        guard SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes) == errSecSuccess else {
            throw CocoaError(.fileWriteUnknown)
        }
        var record = account
        record[kSecValueData as String] = Data(bytes)
        record[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        status = SecItemAdd(record as CFDictionary, nil)
        // 并发窗口可能已抢先写入，重新读取获胜的那一份，绝不覆盖已有项。
        if status == errSecSuccess || status == errSecDuplicateItem {
            status = SecItemCopyMatching(query as CFDictionary, &item)
        }
    }
    guard status == errSecSuccess, let key = item as? Data else {
        throw NSError(domain: NSOSStatusErrorDomain, code: Int(status))
    }
    try setPrivateStorageKey(key: key)
}
#endif

public extension Notification.Name {
    static let parkReaderModeChanged = Notification.Name("ParkReaderModeChanged")
    static let parkHistoryChanged = Notification.Name("ParkHistoryChanged")
    static let parkFavoritesChanged = Notification.Name("ParkFavoritesChanged")
    static let parkHomeSiteVisibilityChanged = Notification.Name("ParkHomeSiteVisibilityChanged")
}

/// 一个进程的认证状态。窗口返回时按单调时钟计算，取消后只接受显式重试。
public struct LibraryLockState: Sendable {
    public private(set) var locked = true
    private var automatic = false
    private var away: TimeInterval?
    public init() {}

    public mutating func load(enabled: Bool) {
        locked = enabled
        automatic = enabled
        away = nil
    }

    public mutating func leave(at time: TimeInterval) {
        if away == nil { away = time }
    }

    public mutating func resume(at time: TimeInterval, grace: Int) {
        defer { away = nil }
        if !locked, let away, time - away >= Double(max(0, grace)) {
            locked = true
            automatic = true
        }
    }

    public mutating func takeAutomaticPrompt() -> Bool {
        guard locked && automatic else { return false }
        automatic = false
        return true
    }

    public mutating func authenticated() { load(enabled: false) }
}

public enum DataSavingMode: String, Sendable {
    case off, standard, searchOnly = "super"

    public var showsHomeFeeds: Bool { self == .off }
    public var searchOnlySources: Bool { self == .searchOnly }
}

public struct LibraryPrivacy: Decodable, Sendable {
    public let adultConfirmed: Bool?
    public let onboarded: Bool?
    public let incognito: Bool?
    public let appLock: Bool?
    public let appLockAfter: Int?
    public let secureScreen: Bool?
    public let blurCovers: Bool?
    public let language: String?
    public let themeMode: Int?
    public let seedColor: UInt32?
    public let autoTranslateContent: Bool?
    public let subscriptionUpdateHours: Int?
    public let subscriptionNotifications: Bool?
    public let subscriptionNotificationPreview: Bool?
    public let homeCategories: [String]?
    public let homeDimension: String?
    public let homeMedia: String?
    public let homeExpandedDomains, homeHiddenSources: [String]?
    public let dataSavingMode: String?
    public var savingMode: DataSavingMode { DataSavingMode(rawValue: dataSavingMode ?? "") ?? .off }
    public let domainOrder: [String]?
    public let autoSourceUpdates: Bool?
    public let proxy: String?

    public var subscriptionHours: Int {
        adultConfirmed == true ? max(0, subscriptionUpdateHours ?? 6) : 0
    }

    public func permitsNotificationPresentation(includesPreview: Bool) -> Bool {
        permitsSubscriptionNotification && (!includesPreview ||
            (subscriptionNotificationPreview == true && appLock != true && secureScreen != true))
    }

    public var permitsSubscriptionNotification: Bool {
        adultConfirmed == true && subscriptionNotifications == true && incognito != true
    }
}

public enum ComicReadingMode: Int32, CaseIterable, Decodable, Sendable {
    case vertical, leftToRight, rightToLeft

    public var label: String {
        switch self {
        case .vertical: return "上下滚动（条漫）"
        case .leftToRight: return "左右翻页（从左到右）"
        case .rightToLeft: return "左右翻页（日漫，从右到左）"
        }
    }
}

public struct ComicReadingSettings: Sendable {
    public let workMode: ComicReadingMode?
    public let defaultMode: ComicReadingMode
    public var effective: ComicReadingMode { workMode ?? defaultMode }
}

private struct ComicDefaults: Decodable, Sendable {
    var readerMode: Int32?
}

public struct ComicAppearance: Decodable, Equatable, Sendable {
    public var background: String
    public var showPageNumber: Bool
    public var keepAwake: Bool
    public var orientation: String
    public var dim: Double
    public var warmth: Double
    public var gray: Bool
    public var inverted: Bool
    public var gap: Double
    public var animated: Bool
    public var dual: String
    public var coverSingle: Bool
    public var splitWide: Bool
    public var crop: Bool
    public var tapEnabled: Bool
    public var tapLayout: Int
    public var invertH: Bool
    public var invertV: Bool

    private enum Keys: String, CodingKey {
        case readerBackground, readerShowPageNumber, keepScreenOn, readerOrientation, readerDim, readerWarm, readerGrayscale, readerInvert
        case readerGap, readerAnimate, readerDual, readerCoverSingle, readerSplitWide, readerCrop
        case tapToPage, readerTapLayout, readerTapInvertH, readerTapInvertV
    }

    public init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: Keys.self)
        background = try values.decodeIfPresent(String.self, forKey: .readerBackground) ?? "black"
        showPageNumber = try values.decodeIfPresent(Bool.self, forKey: .readerShowPageNumber) ?? true
        keepAwake = try values.decodeIfPresent(Bool.self, forKey: .keepScreenOn) ?? true
        orientation = try values.decodeIfPresent(String.self, forKey: .readerOrientation) ?? "auto"
        dim = try values.decodeIfPresent(Double.self, forKey: .readerDim) ?? 0
        warmth = try values.decodeIfPresent(Double.self, forKey: .readerWarm) ?? 0
        gray = try values.decodeIfPresent(Bool.self, forKey: .readerGrayscale) ?? false
        inverted = try values.decodeIfPresent(Bool.self, forKey: .readerInvert) ?? false
        gap = try values.decodeIfPresent(Double.self, forKey: .readerGap) ?? 0
        animated = try values.decodeIfPresent(Bool.self, forKey: .readerAnimate) ?? true
        dual = try values.decodeIfPresent(String.self, forKey: .readerDual) ?? "off"
        coverSingle = try values.decodeIfPresent(Bool.self, forKey: .readerCoverSingle) ?? true
        splitWide = try values.decodeIfPresent(Bool.self, forKey: .readerSplitWide) ?? false
        crop = try values.decodeIfPresent(Bool.self, forKey: .readerCrop) ?? false
        tapEnabled = try values.decodeIfPresent(Bool.self, forKey: .tapToPage) ?? true
        tapLayout = try values.decodeIfPresent(Int.self, forKey: .readerTapLayout) ?? 0
        invertH = try values.decodeIfPresent(Bool.self, forKey: .readerTapInvertH) ?? false
        invertV = try values.decodeIfPresent(Bool.self, forKey: .readerTapInvertV) ?? false
    }

    public mutating func resetFilters() {
        dim = 0; warmth = 0; gray = false; inverted = false
    }

    fileprivate func patch(from original: Self) throws -> String {
        var changed: [String: Any] = [:]
        if background != original.background { changed["readerBackground"] = background }
        if showPageNumber != original.showPageNumber { changed["readerShowPageNumber"] = showPageNumber }
        if keepAwake != original.keepAwake { changed["keepScreenOn"] = keepAwake }
        if orientation != original.orientation { changed["readerOrientation"] = orientation }
        if dim != original.dim { changed["readerDim"] = dim }
        if warmth != original.warmth { changed["readerWarm"] = warmth }
        if gray != original.gray { changed["readerGrayscale"] = gray }
        if inverted != original.inverted { changed["readerInvert"] = inverted }
        if gap != original.gap { changed["readerGap"] = gap }
        if animated != original.animated { changed["readerAnimate"] = animated }
        if dual != original.dual { changed["readerDual"] = dual }
        if coverSingle != original.coverSingle { changed["readerCoverSingle"] = coverSingle }
        if splitWide != original.splitWide { changed["readerSplitWide"] = splitWide }
        if crop != original.crop { changed["readerCrop"] = crop }
        if tapEnabled != original.tapEnabled { changed["tapToPage"] = tapEnabled }
        if tapLayout != original.tapLayout { changed["readerTapLayout"] = tapLayout }
        if invertH != original.invertH { changed["readerTapInvertH"] = invertH }
        if invertV != original.invertV { changed["readerTapInvertV"] = invertV }
        return String(decoding: try JSONSerialization.data(withJSONObject: changed), as: UTF8.self)
    }
}

public struct ComicSpread: Equatable, Sendable {
    public enum Half: Sendable { case left, right }
    public let first: Int32
    public let second: Int32?
    public let half: Half?

    public static func pages(aspects: [Double], dual: Bool, coverSingle: Bool, splitWide: Bool, rtl: Bool) -> [Self] {
        var spreads = [Self]()
        var index = 0
        while index < aspects.count {
            let page = Int32(index)
            if dual && !(index == 0 && coverSingle) && aspects[index] <= 1 &&
                index + 1 < aspects.count && aspects[index + 1] <= 1 {
                spreads.append(Self(first: page, second: page + 1, half: nil))
                index += 2
            } else {
                if !dual && splitWide && aspects[index] > 1 {
                    spreads.append(Self(first: page, second: nil, half: rtl ? .right : .left))
                    spreads.append(Self(first: page, second: nil, half: rtl ? .left : .right))
                } else {
                    spreads.append(Self(first: page, second: nil, half: nil))
                }
                index += 1
            }
        }
        return spreads
    }
}

extension ComicAppearance {
    public enum TapResult { case previous, next, controls }
    public func tap(x: Double, y: Double, mode: ComicReadingMode) -> TapResult {
        guard tapEnabled else { return .controls }
        let horizontal = (mode == .rightToLeft) != invertH ? 1 - x : x
        let vertical = invertV ? 1 - y : y
        let middle = (1.0 / 3)...(2.0 / 3)
        let left = horizontal < middle.lowerBound, top = vertical < middle.lowerBound
        switch tapLayout == 0 ? (mode == .vertical ? 2 : 1) : tapLayout {
        case 1: return left ? .previous : horizontal > middle.upperBound ? .next : .controls
        case 2:
            if middle.contains(horizontal) && middle.contains(vertical) { return .controls }
            return top || left && vertical <= middle.upperBound ? .previous : .next
        case 3: return top ? .controls : left ? .previous : .next
        case 4: return !middle.contains(horizontal) ? .next : vertical > middle.upperBound ? .previous : .controls
        default: return .controls
        }
    }
}

public struct NovelPreferences: Decodable, Sendable {
    public let novelFontSize: Double?
    public let novelFont: String?
    public let novelBold: Bool?
    public let novelJustify: Bool?
    public let novelLetterSpacing: Double?
    public let novelLineHeight: Double?
    public let novelMargin: Double?
    public let novelParagraphGap: Double?
    public let novelIndent: Bool?
    public let novelTheme: String?
    public let novelMode:String?
    public let novelOrientation:String?
    public let novelShowStatus,novelTapToPage,novelAnimate,novelKeepScreenOn:Bool?
    public let novelDim:Double?
    public let novelSpeechRate,novelAutoScroll:Double?
    public let novelBrightness: Double?
    public let translateEngine: String?
}

public enum NovelStyleChange: Sendable {
    case family(String), bold(Bool), justify(Bool), spacing(Double), leading(Double), margin(Double)
    case gap(Double), indent(Bool), theme(String)
    case readingMode(String)
    case readingOrientation(String)
    case showStatus(Bool),tapToPage(Bool),animate(Bool),keepOn(Bool),dim(Double)
    case speechRate(Double),autoSpeed(Double)
    case brightness(Double)

    fileprivate func value() throws -> (String, String) {
        switch self {
        case let .family(v) where ["serif", "system", "monospace"].contains(v):
            return ("novelFont", String(decoding: try JSONEncoder().encode(v), as: UTF8.self))
        case let .bold(v): return ("novelBold", String(v))
        case let .justify(v): return ("novelJustify", String(v))
        case let .spacing(v) where (0...4).contains(v): return ("novelLetterSpacing", String(v))
        case let .leading(v) where (1.2...2.8).contains(v): return ("novelLineHeight", String(v))
        case let .margin(v) where (8...48).contains(v): return ("novelMargin", String(v))
        case let .gap(v) where (0...36).contains(v): return ("novelParagraphGap",String(v))
        case let .indent(v): return ("novelIndent",String(v))
        case let .showStatus(v):return ("novelShowStatus",String(v))
        case let .tapToPage(v):return ("novelTapToPage",String(v))
        case let .animate(v):return ("novelAnimate",String(v))
        case let .keepOn(v):return ("novelKeepScreenOn",String(v))
        case let .dim(v) where v.isFinite && (0...0.7).contains(v):return ("novelDim",String(v))
        case let .speechRate(v) where v.isFinite && (0.2...0.8).contains(v):return ("novelSpeechRate",String(v))
        case let .autoSpeed(v) where v.isFinite && (10...100).contains(v):return ("novelAutoScroll",String(v))
        case let .brightness(v) where v == -1 || (v.isFinite && (0...1).contains(v)):return ("novelBrightness",String(v))
        case let .readingMode(v) where ["paged","scroll"].contains(v):
            return ("novelMode",String(decoding:try JSONEncoder().encode(v),as:UTF8.self))
        case let .readingOrientation(v) where ["auto","portrait","landscape"].contains(v):
            return ("novelOrientation",String(decoding:try JSONEncoder().encode(v),as:UTF8.self))
        case let .theme(v) where ["paper","white","green","dark","system"].contains(v):
            return ("novelTheme",String(decoding: try JSONEncoder().encode(v),as: UTF8.self))
        default: throw CocoaError(.coderInvalidValue)
        }
    }
}

/// 页面或窗口拥有一个会话。核心调用不占主线程，关闭会话会等待已接受的调用退出。
public actor ProgressSession {
    public struct BackupPreferences: Decodable, Sendable {
        public let autoBackupHours: Int?
        public let autoBackupKeep: Int?
    }

    public var backupFolder: URL { directory.appendingPathComponent("backups", isDirectory: true) }

    private func backupTimestamp() -> String {
        let format = DateFormatter()
        format.locale = Locale(identifier: "en_US_POSIX")
        format.dateFormat = "yyyyMMdd_HHmmss"
        return format.string(from: Date())
    }

    public func backupPreferences() async throws -> BackupPreferences {
        try await preferences(BackupPreferences.self)
    }

    public func updateBackupInterval(_ hours: Int) async throws {
        guard [0, 12, 24, 72, 168].contains(hours) else { throw CocoaError(.coderInvalidValue) }
        try await run { store, _ in try store.savePreference(name: "autoBackupHours", json: String(hours)) }
        try await checkScheduledBackup()
    }

    public func updateBackupRetention(_ count: Int) async throws {
        guard [1, 2, 3, 5, 10].contains(count) else { throw CocoaError(.coderInvalidValue) }
        try await run { store, _ in try store.savePreference(name: "autoBackupKeep", json: String(count)) }
    }

    public func checkScheduledBackup() async throws {
        let folder = backupFolder.path
        let stamp = backupTimestamp()
        _ = try await run { store, request in
            try store.automaticBackupIfDue(directory: folder, timestamp: stamp, request: request)
        }
    }

    public func createBackup(library: Bool, settings: Bool, sources: Bool, credentials: Bool, password: String?) async throws {
        guard library || settings || sources else { throw CocoaError(.coderInvalidValue) }
        let folder = backupFolder.path
        let stamp = backupTimestamp()
        _ = try await run { store, request in
            try store.createBackup(directory: folder, timestamp: stamp, scope: sources && credentials ? .withCredentials : .manual,
                                  library: library, settings: settings, sources: sources, password: password, request: request)
        }
    }

    public func localBackups() async throws -> [URL] {
        let folder = backupFolder
        return try await run { _, _ in
            let keys: Set<URLResourceKey> = [.isRegularFileKey, .isSymbolicLinkKey]
            do {
                return try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: Array(keys))
                    .filter {
                        guard $0.pathExtension == "parkbak" else { return false }
                        let attributes = try $0.resourceValues(forKeys: keys)
                        return attributes.isRegularFile == true && attributes.isSymbolicLink == false
                    }
                    .sorted { $0.lastPathComponent > $1.lastPathComponent }
            } catch let error as CocoaError where error.code == .fileReadNoSuchFile { return [] }
        }
    }

    public func deleteBackup(_ url: URL) async throws {
        let folder = backupFolder.standardizedFileURL
        try await run { _, _ in
            guard url.isFileURL, url.pathExtension == "parkbak",
                  url.standardizedFileURL.deletingLastPathComponent().path == folder.path,
                  url.resolvingSymlinksInPath().path == folder.resolvingSymlinksInPath().appendingPathComponent(url.lastPathComponent).path,
                  try url.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile == true else {
                throw CocoaError(.fileReadInvalidFileName)
            }
            try FileManager.default.removeItem(at: url)
        }
    }
    private struct Pending: Sendable {
        let request: Request
        let join: @Sendable () async -> Void
    }

    private var store: ProgressStore?
    let directory: URL
    private var pending: [UUID: Pending] = [:]
    var downloadRequests: [LibraryWorkID: [UUID: Request]] = [:]
    var gameRequests: [[String]: Request] = [:]

    private init(store: ProgressStore, directory: URL) {
        self.store = store
        self.directory = directory
    }

    public static func open(directory: URL) async throws -> ProgressSession {
        let store = try await Task.detached {
            #if os(macOS) || os(iOS)
            try openPrivateStorage()
            return try ProgressStore.openLibraryWithBrowser(supportDirectory: directory.path, browser: SiteCookieRecovery())
            #else
            return try ProgressStore.openLibrary(supportDirectory: directory.path)
            #endif
        }.value
        try Task.checkCancellation()
        try? await AppleRuntimeDiagnostics.shared.start(directory)
        return ProgressSession(store: store, directory: directory)
    }

    #if os(macOS) || os(iOS)
    public static func openApplicationLibrary() async throws -> ProgressSession {
        var directory = try FileManager.default.url(for: .applicationSupportDirectory,
                                                    in: .userDomainMask, appropriateFor: nil, create: true)
        #if os(macOS)
        // 与原宿主的 path_provider_foundation 一致，macOS 的支持目录包含 Bundle ID。
        guard let id = Bundle.main.bundleIdentifier, !id.isEmpty else {
            throw CocoaError(.fileNoSuchFile)
        }
        directory.appendPathComponent(id, isDirectory: true)
        #endif
        return try await open(directory: directory)
    }
    #endif

    public func read(_ key: ChapterKey) async throws -> ChapterProgress? {
        try await run { store, _ in try store.read(key: key) }
    }

    public func privacySettings() async throws -> LibraryPrivacy {
        try await preferences(LibraryPrivacy.self)
    }

    public func shortVideoLimits() async throws -> (preload: Int, retained: Int) {
        struct Limits: Decodable, Sendable { let shortVideoPreloadCount, shortVideoRetainedCount: Int? }
        let value = try await preferences(Limits.self)
        return (min(20, max(0, value.shortVideoPreloadCount ?? 2)), min(5, max(0, value.shortVideoRetainedCount ?? 2)))
    }

    public func setShortVideoLimit(preload: Bool, value: Int) async throws {
        guard (0...(preload ? 20 : 5)).contains(value) else { throw CocoaError(.coderInvalidValue) }
        try await run { store, _ in try store.savePreference(name: preload ? "shortVideoPreloadCount" : "shortVideoRetainedCount", json: String(value)) }
    }

    public func readChapterIDs(source: String, work: String) async throws -> Set<String> {
        try await run { store, _ in Set(try store.readChapterIds(source: source, work: work)) }
    }

    public func markChapters(_ chapters: [OfflineChapter], source: String, work: String, read: Bool) async throws {
        try await run { store, _ in try store.markChaptersRead(source: source, work: work, chapters: chapters, read: read) }
    }

    public func clearCache(home: Bool) async throws {
        let cache = try FileManager.default.url(for: .cachesDirectory, in: .userDomainMask,
                                               appropriateFor: nil, create: true)
        try await run { store, _ in try store.clearStorageCache(cacheDirectory: cache.path, home: home) }
    }

    public func deleteReadDownloads() async throws -> UInt64 {
        try await run { store, _ in try store.deleteReadDownloads() }
    }

    public func comicReadingSettings(_ key: ChapterKey) async throws -> ComicReadingSettings {
        let defaults = try await preferences(ComicDefaults.self)
        let stored = try await run { store, _ in try store.readerMode(key: key) }
        return ComicReadingSettings(workMode: stored.flatMap(ComicReadingMode.init(rawValue:)),
            defaultMode: defaults.readerMode.flatMap(ComicReadingMode.init(rawValue:)) ?? .vertical)
    }

    public func setComicMode(_ key: ChapterKey, mode: ComicReadingMode?) async throws {
        try await run { store, _ in try store.setReaderMode(key: key, mode: mode?.rawValue) }
        await MainActor.run { NotificationCenter.default.post(name: .parkReaderModeChanged, object: nil) }
    }

    public func promoteComicMode(_ key: ChapterKey) async throws {
        try await run { store, _ in
            guard let raw = try store.readerMode(key: key), ComicReadingMode(rawValue: raw) != nil else {
                throw CocoaError(.coderInvalidValue)
            }
            try store.savePreference(name: "readerMode", json: String(raw))
        }
        await MainActor.run { NotificationCenter.default.post(name: .parkReaderModeChanged, object: nil) }
    }

    public func comicAppearance() async throws -> ComicAppearance { try await preferences(ComicAppearance.self) }

    public func saveComicAppearance(_ values: ComicAppearance, from original: ComicAppearance) async throws {
        guard original != values else { return }
        let json = try values.patch(from: original)
        try await run { store, _ in try store.saveReaderPreferences(json: json) }
        await MainActor.run { NotificationCenter.default.post(name: .parkReaderModeChanged, object: nil) }
    }

    public func novelSettings() async throws -> NovelPreferences {
        try await preferences(NovelPreferences.self)
    }

    func preferences<T: Decodable & Sendable>(_ type: T.Type) async throws -> T {
        let file = directory.appendingPathComponent("park/settings.json")
        return try await run { _, _ in
            let data: Data
            do { data = try Data(contentsOf: file) }
            catch let error as CocoaError where error.code == .fileReadNoSuchFile {
                data = Data("{}".utf8)
            }
            return try JSONDecoder().decode(type, from: data)
        }
    }

    public func confirmAge() async throws {
        try await run { store, _ in try store.savePreference(name: "adultConfirmed", json: "true") }
    }

    public func setIncognito(_ enabled: Bool) async throws {
        await AuthorPlaylistFiles.shared.changingPrivacy(directory, begin: true)
        do { try await run { store, _ in try store.savePreference(name: "incognito", json: enabled ? "true" : "false") } }
        catch { await AuthorPlaylistFiles.shared.changingPrivacy(directory, begin: false); throw error }
        await AuthorPlaylistFiles.shared.changingPrivacy(directory, begin: false)
    }

    public func saveAuthorVideoPosition(_ value: MediaPosition, permission: AuthorPlaylistPermission) async throws {
        guard let store else { throw CancellationError() }
        let request = Request()
        try await withTaskCancellationHandler {
            try await AuthorPlaylistFiles.shared.savePosition(value, store: store, root: directory, permission: permission, request: request)
        } onCancel: { request.cancel() }
    }

    public func setPrivacyPreference(_ name: String, enabled: Bool) async throws {
        guard ["blurCovers", "secureScreen", "appLock", "subscriptionNotifications", "subscriptionNotificationPreview", "autoSourceUpdates"].contains(name) else {
            throw CocoaError(.coderInvalidValue)
        }
        try await run { store, _ in try store.savePreference(name: name, json: enabled ? "true" : "false") }
    }

    public static func proxySummary(_ value: String) -> String? {
        guard !value.contains(where: { $0.isWhitespace || $0 == "\\" }),
              let url = URLComponents(string: value.contains("://") ? value : "http://" + value),
              ["http","https"].contains(url.scheme?.lowercased() ?? ""), url.user == nil, url.password == nil,
              let host = url.host, !host.isEmpty, url.url != nil,
              let port = url.port, (1...65535).contains(port),
              url.path.isEmpty || url.path == "/", url.query == nil, url.fragment == nil else { return nil }
        return host + ":" + String(port)
    }

    public func setPreference(_ name: String, json: String) async throws {
        guard ["language", "themeMode", "seedColor", "autoTranslateContent", "homeCategories", "domainOrder", "proxy", "appLockAfter", "subscriptionUpdateHours", "onboarded", "dataSavingMode"].contains(name) else {
            throw CocoaError(.coderInvalidValue)
        }
        if name == "proxy" {
            let value = try JSONDecoder().decode(String.self, from: Data(json.utf8))
            guard value.isEmpty || Self.proxySummary(value) != nil else { throw CocoaError(.coderInvalidValue) }
        }
        try await run { store, _ in try store.savePreference(name: name, json: json) }
    }

    public func setDiscoveryScope(dimension: String, media: String) async throws {
        try await run { store, _ in try store.saveDiscoveryScope(dimension: dimension, media: media) }
    }

    public func setHomeDomain(_ domain: String, expanded: Bool) async throws -> [String] {
        try await run { store, _ in try store.setHomeMembership(name: "homeExpandedDomains", entry: domain, enabled: expanded) }
    }

    public func setHomeSite(_ source: String, visible: Bool) async throws -> [String] {
        let hidden = try await run { store, _ in
            try store.setHomeMembership(name: "homeHiddenSources", entry: source, enabled: !visible)
        }
        await MainActor.run { NotificationCenter.default.post(name: .parkHomeSiteVisibilityChanged, object: nil) }
        return hidden
    }

    public func completeOnboarding(categories: [String], secureScreen: Bool, blurCovers: Bool = false) async throws {
        try await run { store, _ in
            try store.completeOnboarding(categories: categories, secureScreen: secureScreen, blurCovers: blurCovers)
        }
    }

    public func libraryWorks() async throws -> [LibraryWork] {
        try await run { store, _ in try store.libraryWorks() }
    }

    public func removeHistory(_ works: [LibraryWork]) async throws {
        let entries = works.compactMap { work -> HistoryPosition? in
            guard let time = work.historyMs else { return nil }
            return HistoryPosition(source: work.source, work: work.workId, chapterTitle: nil, pageCount: 0,
                                   position: nil, timeMs: time)
        }
        try await run { store, _ in try store.removeHistoryPositions(entries: entries) }
        await MainActor.run { NotificationCenter.default.post(name: .parkHistoryChanged, object: nil) }
    }

    public func historyPositionsByWork() async throws -> [LibraryWorkID: HistoryPosition] {
        try await run { store, _ in
            var result = [LibraryWorkID: HistoryPosition]()
            for entry in try store.historyPositions() {
                result[LibraryWorkID(source: entry.source, work: entry.work)] = entry
            }
            return result
        }
    }

    public nonisolated static func historyResumeChapter(_ work: LibraryWork, _ p: HistoryPosition?) -> String? {
        guard let p, p.source == work.source, p.work == work.workId, p.timeMs == work.historyMs else { return nil }
        if work.source == "tavern-session" { return work.workId }
        guard ["comic","novel","bundle","video","voice"].contains(work.media), work.contentDomain != "live",
              p.pageCount > 0 || p.position != nil || ["video","voice"].contains(work.media) else { return nil }
        if let id = work.historyChapter, !id.isEmpty { return id }
        return work.chapters.first?.id
    }

    public func historyGrid() async throws -> Bool {
        struct Layout: Decodable, Sendable { let historyDisplay: String? }
        return try await preferences(Layout.self).historyDisplay == "grid"
    }

    public func setHistoryGrid(_ enabled: Bool) async throws {
        try await run { store, _ in try store.savePreference(name: "historyDisplay", json: enabled ? "\"grid\"" : "\"list\"") }
    }

    public func shelfCategories() async throws -> [LibraryCategory] {
        try await run { store, _ in try store.libraryCategories(source: nil, work: nil) }
    }

    public func downloadCategories(_ work: LibraryWork) async throws -> [LibraryCategory] {
        try await run { store, _ in try store.libraryCategories(source: work.source, work: work.workId) }
    }

    public func editDownloadCategories(_ work: LibraryWork, added: [Int64], removed: [Int64]) async throws {
        try await run { store, _ in
            try store.editDownloadCategories(source: work.source, work: work.workId, chapter: nil, added: added, removed: removed)
        }
        await Self.favoritesChanged([])
    }

    public func isFavorite(source: String, work: String) async throws -> Bool {
        try await run { store, _ in try store.isFavorite(source: source, work: work) }
    }

    @MainActor static func favoritesChanged(_ affected: Set<LibraryWorkID>) {
        NotificationCenter.default.post(name: .parkFavoritesChanged, object: affected)
    }

    public func similarFavorite(source: String, id: String, title: String) async throws -> SimilarFavorite? {
        try await run { store, _ in try store.similarFavorite(source: source, id: id, title: title) }
    }

    public func askForFavoriteCategory(_ enabled: Bool) async throws {
        try await run { store, _ in try store.savePreference(name: "askCategoryOnFavorite", json: String(enabled)) }
    }

    public func shelfPreferences() async throws -> ShelfPreferences {
        try await preferences(ShelfPreferences.self)
    }

    public func shelfGrid() async throws -> Bool {
        struct Layout: Decodable, Sendable { let libraryDisplay: String? }
        return try await preferences(Layout.self).libraryDisplay != "list"
    }

    public func downloadDisplayMode() async throws -> String {
        struct Mode:Decodable,Sendable {let downloadDisplay:String?}
        return try await preferences(Mode.self).downloadDisplay == "grid" ? "grid" : "list"
    }
    /// 只提供原作品行的匿名 HTTPS 封面提示；真正读取仍需 sourceImages 的来源、地址及重定向验证。
    public func downloadCoverDescriptor(_ work: LibraryWork) async throws -> (String,Bool)? {
        guard work.source != "local",work.media != "bundle" else{return nil}
        return try await run{store,_ in
            guard let raw=try store.storedWork(source:work.source,work:work.workId),
                  let row=try JSONSerialization.jsonObject(with:Data(raw.utf8)) as? [String:Any],
                  let address=row["cover"] as? String,address.utf8.count<=16384,!address.contains("\\"),
                  !address.unicodeScalars.contains(where:{CharacterSet.controlCharacters.contains($0) || CharacterSet.whitespacesAndNewlines.contains($0)}),
                  let c=URLComponents(string:address),c.scheme?.lowercased()=="https",c.user==nil,c.password==nil,
                  c.host?.isEmpty==false else{return nil}
            return (address,row["coverBlurred"] as? Bool == true)
        }
    }
    public func setDownloadDisplayMode(_ mode:String)async throws{
        guard mode=="grid" || mode=="list" else{throw StorageError.Conflict}
        try await run{store,_ in try store.savePreference(name:"downloadDisplay",json:mode=="grid" ? "\"grid\"" : "\"list\"")}
    }

    public func setShelfGrid(_ enabled: Bool) async throws {
        try await run { store, _ in
            try store.savePreference(name: "libraryDisplay", json: enabled ? "\"grid\"" : "\"list\"")
        }
        await Self.favoritesChanged([])
    }

    public func saveShelfOptions(_ options: ShelfPreferences) async throws {
        let encoded = String(decoding: try JSONEncoder().encode(options), as: UTF8.self)
        try await run { store, _ in try store.saveShelfPreferences(json: encoded) }
    }

    public func favoriteStats() async throws -> [String: FavoriteCardInfo] {
        try await run { store, _ in
            try JSONDecoder().decode([String: FavoriteCardInfo].self, from: Data(try store.favoriteCardStats().utf8))
        }
    }

    public func editFavorites(_ works: [LibraryWork], action: FavoriteEdit) async throws {
        let keys = works.map { FavoriteIdentity(source: $0.source, work: $0.workId) }
        try await run { store, _ in try store.editFavorites(works: keys, action: action) }
        if case .remove = action {
            await Self.favoritesChanged(Set(works.map(\.libraryID)))
        } else {
            await Self.favoritesChanged([])
        }
    }

    public func nameShelfCategory(_ name: String, id: Int64? = nil) async throws {
        try await run { store, _ in try store.nameCategory(id: id, name: name) }
        await Self.favoritesChanged([])
    }

    public func removeShelfCategory(_ id: Int64) async throws {
        try await run { store, _ in try store.removeCategory(id: id) }
        await Self.favoritesChanged([])
    }

    public func reorderShelfCategories(_ ids: [Int64]) async throws {
        try await run { store, _ in try store.reorderCategories(ordered: ids) }
        await Self.favoritesChanged([])
    }

    public func chapterImages(_ key: ChapterKey, cache: URL) async throws -> ChapterImages {
        try await run { store, _ in try store.chapterImages(key: key, cacheDirectory: cache.path) }
    }

    public func offlineVideo(_ key: ChapterKey) async throws -> PlaybackSession {
        try await run { store, request in try store.offlineVideo(key: key, request: request) }
    }

    public func offlineNovel(_ key: ChapterKey, locale: String, engine: String) async throws -> NovelDocument {
        try await run { store, _ in try store.offlineNovel(key: key, locale: locale, engine: engine) }
    }

    public func workNotes(_ key: ChapterKey) async throws -> [NovelNote] {
        try await run { store, _ in try store.novelWorkNotes(source: key.source, workId: key.workId) }
    }

    public func changeNote(_ entry: NovelNote, in key: ChapterKey,
                           previous: Int64?, delete: Bool = false) async throws {
        try await run { store, _ in
            try store.changeNovelNote(key: key, entry: entry, expectedTime: previous, delete: delete)
        }
    }

    public func setNovelFontSize(_ size: Double) async throws {
        guard size.isFinite, (12...42).contains(size) else { throw CocoaError(.fileWriteUnknown) }
        try await run { store, _ in try store.savePreference(name: "novelFontSize", json: String(size)) }
    }

    public func setNovelStyle(_ change: NovelStyleChange) async throws -> NovelPreferences {
        let (name, json) = try change.value()
        try await run { store, _ in try store.savePreference(name: name, json: json) }
        return try await novelSettings()
    }

    public func pageImage(_ images: ChapterImages, index: Int32, crop: Bool = false) async throws -> PageImage {
        try await run { _, request in try images.image(index: index, crop: crop, preload: false, request: request) }
    }

    public func readerImageOptions() async throws -> (concurrency:Int,preload:Int,deleteAfterRead:Bool) {
        struct Config:Decodable,Sendable {let imageConcurrency,preloadPages:Int?;let deleteAfterRead:Bool?}
        let value=try await preferences(Config.self)
        return (min(12,max(2,value.imageConcurrency ?? 6)),min(10,max(0,value.preloadPages ?? 4)),value.deleteAfterRead == true)
    }
    public func setReaderImageConcurrency(_ n:Int) async throws {
        guard (2...12).contains(n) else {throw CocoaError(.coderInvalidValue)}
        try await run {store,_ in try store.savePreference(name:"imageConcurrency",json:String(n))}
    }
    public func setReaderPreloadPages(_ n:Int) async throws {
        guard (0...10).contains(n) else {throw CocoaError(.coderInvalidValue)}
        try await run {store,_ in try store.savePreference(name:"preloadPages",json:String(n))}
    }
    public func setDeleteAfterRead(_ enabled:Bool) async throws {
        guard let store else{throw CancellationError()}
        try await AuthorPlaylistFiles.shared.setDeleteAfterRead(enabled,store:store)
    }
    /// Only future sheet indexes, never creates a reading or completion event.
    public func prefetchComicPages(_ images:ChapterImages,after current:Int32,crop:Bool) async throws {
        let n=try await readerImageOptions().preload
        guard n>0,current>=0 else{return}
        try await run {_,request in
            let first=Int64(current)+1,end=min(Int64(images.count()),first+Int64(n))
            guard first<end else{return}
            for index in first..<end {
                try Task.checkCancellation()
                _=try images.image(index:Int32(index),crop:crop,preload:true,request:request)
            }
        }
    }
    /// Call only after the selected comic page or novel anchor was actually displayed.
    public func turnReaderPage(_ turn:PageTurn) async throws -> ChapterProgress {
        guard let store else{throw CancellationError()}
        let access=try await authorPlaylistPermission(), request=Request()
        return try await withTaskCancellationHandler {
            try await AuthorPlaylistFiles.shared.commitReaderTurn(turn,store:store,root:directory,permission:access,request:request)
        } onCancel:{request.cancel()}
    }

    public func turnPage(_ turn: PageTurn) async throws -> ChapterProgress {
        try await run { try $0.turnPage(turn: turn, request: $1) }
    }

    public func snapshot() async throws -> ProgressSnapshot {
        try await run { try $0.snapshot(request: $1) }
    }

    public func changes(since revision: Int64) async throws -> Changes {
        try await run { store, _ in try store.changesSince(after: revision) }
    }

    public func savePosition(_ position: MediaPosition, bundle: ChapterKey? = nil) async throws -> ChapterProgress {
        try await run { store, request in
            do { return try store.savePosition(position: position, request: request) }
            catch StorageError.MissingWork {
                guard let bundle else { throw StorageError.MissingWork }
                return try store.saveBundlePosition(parent: bundle, position: position, request: request)
            }
        }
    }

    func run<T: Sendable>(request: Request = Request(), _ operation: @escaping @Sendable (ProgressStore, Request) throws -> T) async throws -> T {
        guard let store else { throw CancellationError() }
        try Task.checkCancellation()
        let id = UUID()
        let task = Task.detached { try operation(store, request) }
        pending[id] = Pending(request: request, join: { _ = await task.result })
        defer { pending.removeValue(forKey: id) }
        do {
            let result = try await withTaskCancellationHandler {
                try await task.value
            } onCancel: {
                request.cancel()
            }
            try Task.checkCancellation()
            guard self.store != nil else { throw CancellationError() }
            return result
        } catch StorageError.Cancelled {
            throw CancellationError()
        } catch SourceFailure.Cancelled {
            throw CancellationError()
        }
    }

    public func close() async {
        store = nil
        let calls = Array(pending.values)
        for call in calls { call.request.cancel() }
        for call in calls { await call.join() }
    }
}

public struct FavoriteCardInfo: Decodable, Sendable {
    public let added, updated, unread: Int64
    public let downloaded, oneShot: Bool
    public let cover: String?
}

// The same actor that changes the privacy epoch performs the final check and synchronous disk write.
private extension AuthorPlaylistFiles {
    func cacheNovel(_ passage: TranslatedPassage, text: String, locale: String, engine: String,
                    root: URL, store: ProgressStore, permission: AuthorPlaylistPermission) throws {
        try Task.checkCancellation()
        guard try allows(root, permission) else { return }
        try store.saveNovelTranslation(text: text, locale: locale, engine: engine, passages: [passage])
    }
}

public extension ProgressSession {
    func novelTranslator(document: NovelDocument, locale: String, engine: String,
                         temporary: Bool) async throws -> AppleNovelTranslation {
        guard !locale.isEmpty, !engine.isEmpty else { throw SiteReadError.malformed }
        let access = temporary ? nil : try await authorPlaylistPermission()
        let store: ProgressStore = try await run { store, _ in store }
        return AppleNovelTranslation(document: document, locale: locale, engine: engine,
                                    root: directory, store: store, permission: access)
    }
}

/// Each call translates at most one source range. Never starts a network request on opening a reader.
public actor AppleNovelTranslation {
    private let text: String, locale: String, engine: String, root: URL, store: ProgressStore
    private let permission: AuthorPlaylistPermission?
    private let ranges: [NovelTranslationRange]
    private var passages: [Int32: TranslatedPassage] = [:]
    private var busy = false
    private var unsaved: TranslatedPassage?
    fileprivate init(document: NovelDocument, locale: String, engine: String, root: URL,
                     store: ProgressStore, permission: AuthorPlaylistPermission?) {
        text = document.text; self.locale = locale; self.engine = engine; self.root = root
        self.store = store; self.permission = permission
        ranges = novelTranslationRanges(text: document.text)
        let valid = Dictionary(uniqueKeysWithValues: ranges.map { ($0.start, $0.end) })
        for p in document.translation where !p.translation.isEmpty {
            if let start = Int32(exactly: p.start), let end = Int32(exactly: p.end), valid[start] == end { passages[start] = p }
        }
    }
    public func snapshot() -> [TranslatedPassage] { passages.values.sorted { $0.start < $1.start } }
    private func pending(_ anchor: Int32?) -> [NovelTranslationRange] {
        ranges.filter { r in
            guard passages[r.start] == nil else { return false }
            guard let anchor else { return true }
            return Int64(r.end) > Int64(anchor) - 800 && Int64(r.start) < Int64(anchor) + 2400
        }
    }
    public func remaining(near anchor: Int32?) -> Int { pending(anchor).count }
    private func flush() async throws {
        if let p = unsaved, let permission {
            try await AuthorPlaylistFiles.shared.cacheNovel(p, text: text, locale: locale, engine: engine,
                                                            root: root, store: store, permission: permission)
        }
        unsaved = nil
    }
    public func step(near anchor: Int32?, translate: @Sendable (String) async throws -> String) async throws -> Bool {
        guard !busy else { throw StorageError.Conflict }
        busy = true; defer { busy = false }
        try Task.checkCancellation()
        try await flush()
        let candidates = pending(anchor)
        let next: NovelTranslationRange?
        if let a = anchor {
            next = candidates.min { abs(Int64($0.start) - Int64(a)) < abs(Int64($1.start) - Int64(a)) }
        } else { next = candidates.first }
        guard let r = next else { return false }
        let piece = (text as NSString).substring(with: NSRange(location: Int(r.start), length: Int(r.end-r.start)))
        let translated = try await translate(piece)
        try Task.checkCancellation()
        guard !translated.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { throw SiteReadError.malformed }
        let p = TranslatedPassage(start: Int64(r.start), end: Int64(r.end), translation: translated)
        passages[r.start] = p; unsaved = p
        try await flush()
        return true
    }
}

public struct ShelfPreferences: Codable, Sendable {
    public var librarySort = "added", libraryFilterKind = "all"
    public var librarySortAsc = false, libraryFilterUnread = false, libraryFilterDownloaded = false
    public var libraryFilterSources: [String] = []
    public var gridColumns = 0
    public var badgeSource = true, badgeUnread = true, badgeDownloaded = true

    public init() {}
    public init(from decoder: Decoder) throws {
        let fields = try decoder.container(keyedBy: CodingKeys.self)
        librarySort = try fields.decodeIfPresent(String.self, forKey: .librarySort) ?? librarySort
        libraryFilterKind = try fields.decodeIfPresent(String.self, forKey: .libraryFilterKind) ?? libraryFilterKind
        librarySortAsc = try fields.decodeIfPresent(Bool.self, forKey: .librarySortAsc) ?? librarySortAsc
        libraryFilterUnread = try fields.decodeIfPresent(Bool.self, forKey: .libraryFilterUnread) ?? libraryFilterUnread
        libraryFilterDownloaded = try fields.decodeIfPresent(Bool.self, forKey: .libraryFilterDownloaded) ?? libraryFilterDownloaded
        libraryFilterSources = try fields.decodeIfPresent([String].self, forKey: .libraryFilterSources) ?? []
        let columns = try fields.decodeIfPresent(Int.self, forKey: .gridColumns) ?? 0
        gridColumns = [2, 3, 4].contains(columns) ? columns : 0
        badgeSource = try fields.decodeIfPresent(Bool.self, forKey: .badgeSource) ?? badgeSource
        badgeUnread = try fields.decodeIfPresent(Bool.self, forKey: .badgeUnread) ?? badgeUnread
        badgeDownloaded = try fields.decodeIfPresent(Bool.self, forKey: .badgeDownloaded) ?? badgeDownloaded
    }
}
