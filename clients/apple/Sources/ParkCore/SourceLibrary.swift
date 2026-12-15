import CoreFoundation
import Foundation

public struct PlaybackPageError: Error {
  public let page: PlaybackConfirmation
}

/// 同一应用的窗口共用站点服务。资源文件与脚本均来自当前安装包。
public final class SourceLibrary: BundledScripts, @unchecked Sendable {
  let resources: URL
  private let cache: URL
  private let lock = NSLock()
  private var active: (directory: URL, proxy: String, service: SourceService)?

  public init(resources: URL, cache: URL) {
    self.resources = resources
    self.cache = cache
  }

  public func asset(name: String) -> Data? {
    guard name.hasSuffix(".js"), URL(fileURLWithPath: name).lastPathComponent == name else {
      return nil
    }
    return try? Data(contentsOf: resources.appendingPathComponent(name))
  }

  func bundledSites() throws -> [(String, String)] {
    struct Entry: Decodable { let key: String; let name: String }
    struct Index: Decodable { let sources: [Entry] }
    let data = try Data(contentsOf: resources.appendingPathComponent("index.json"))
    return try JSONDecoder().decode(Index.self, from: data).sources.map { ($0.key, $0.name) }
  }

  // A backup review must not seed the bundled catalog just to inspect one missing key.
  func restoreReviewService(directory: URL) throws -> SourceService {
    lock.lock();defer {lock.unlock()}
    if let active,active.directory==directory {return active.service}
    try FileManager.default.createDirectory(at:cache,withIntermediateDirectories:true)
    return try SourceService(support:directory.path,cacheDirectory:cache.path,
      polyfills:String(contentsOf:resources.appendingPathComponent("park_polyfills.js"),encoding:.utf8),
      proxy:"",systemRoots:[])
  }
  func refreshAfterRestoreInstall(directory: URL) {
    lock.lock();defer {lock.unlock()}
    if active?.directory==directory {active=nil}
  }

  func service(directory: URL, request: Request) throws -> SourceService {
    lock.lock()
    defer { lock.unlock() }
    struct Network: Decodable { let proxy: String? }
    let setting = directory.appendingPathComponent("park/settings.json")
    let proxy: String
    do {
      proxy = try JSONDecoder().decode(Network.self, from: Data(contentsOf: setting)).proxy ?? ""
    } catch let error as CocoaError where error.code == .fileReadNoSuchFile { proxy = "" }
    if let active, active.directory == directory, active.proxy == proxy { return active.service }
    try FileManager.default.createDirectory(at: cache, withIntermediateDirectories: true)
    let script = try String(
      contentsOf: resources.appendingPathComponent("park_polyfills.js"), encoding: .utf8)
    let index = try String(
      contentsOf: resources.appendingPathComponent("index.json"), encoding: .utf8)
    let service: SourceService
    if let browser = AppleSourceBrowser(proxy: proxy) {
      service = try SourceService.newWithBrowser(
        support: directory.path, cacheDirectory: cache.path, polyfills: script, proxy: proxy,
        systemRoots: [], browser: browser)
    } else {
      service = try SourceService(
        support: directory.path, cacheDirectory: cache.path, polyfills: script, proxy: proxy,
        systemRoots: [])
    }
    try service.loadBundledPlugins(index: index, assets: self, request: request)
    active = (directory, proxy, service)
    return service
  }
}

public struct InstalledSite: Identifiable, Sendable {
  public struct Feed: Sendable {
    public let key: String
    fileprivate let defaults: Data
  }
  public let key: String
  public let name: String?
  public let category: String?
  public let mediaType: String?
  public let browseLayout: String?
  public let brandColor: String?
  public let reverseCategory: String?
  public let entryFeed: Feed?
  public let search: Bool?
  public let searchSuggestions: Bool
  public let detail: Bool
  public let comments: Bool
  public let related: Bool
  public let gameResources: Bool
  public let thumbnails: Bool
  public let album: Bool
  public let interaction: Bool
  public let favorites: Bool
  public let favoriteFolders: Bool
  public let favoriteTarget: Bool
  public let random: Bool
  fileprivate let resolveLink: Bool
  public let subscriptionUpdates: Bool
  public let nativeVideo: Bool
  public let supportsReverseImage: Bool
  public let unavailable: Bool?
  let rankings: Bool
  public let metadataSearch: Bool
  public let metadataDetail: Bool
  public let metadataMagnets: Bool
  let rankingOnly: Bool?
  let metadata: Bool?
  private let rankingCategories: [String]
  public var isBrowsableSite: Bool {
    rankingOnly != true && metadata != true && reverseOnly != true
      && (entryFeed != nil || search == true || unavailable == true)
  }
  public func offersReference(in domain: String) -> Bool {
    (metadata == true || (rankingOnly == true && metadataDetail))
      && (category == domain || rankingCategories.contains(domain))
  }
  let reverseOnly: Bool?
  public var id: String { key }

  fileprivate init(_ site: [String: Any]) throws {
    guard let id = site["key"] as? String, !id.isEmpty else { throw SiteReadError.malformed }
    key = id
    name = site["name"] as? String
    category = site["category"] as? String
    mediaType = site["type"] as? String
    browseLayout = site["browseLayout"] as? String
    brandColor = site["color"] as? String
    reverseCategory = site["reverseCategory"] as? String
    search = site["search"] as? Bool
    searchSuggestions = site["searchSuggestions"] as? Bool == true
    detail = site["detail"] as? Bool == true
    comments = site["comments"] as? Bool == true
    related = site["related"] as? Bool == true
    gameResources = site["gameResources"] as? Bool == true
    thumbnails = site["thumbnails"] as? Bool == true
    album = site["album"] as? Bool == true
    interaction = site["interaction"] as? Bool == true
    favorites = site["favorites"] as? Bool == true
    favoriteFolders = site["favoriteFolders"] as? Bool == true
    favoriteTarget = site["favoriteTarget"] as? Bool == true
    random = site["random"] as? Bool == true
    resolveLink = site["resolveLink"] as? Bool == true
    subscriptionUpdates = site["subscriptionUpdates"] as? Bool == true
    nativeVideo = site["nativeVideo"] as? Bool == true
    supportsReverseImage = site["reverse"] as? Bool == true
    unavailable = site["unavailable"] as? Bool
    rankings = site["rankings"] as? Bool == true
    metadataSearch = site["metadataSearch"] as? Bool == true
    metadataDetail = site["metadataDetail"] as? Bool == true
    metadataMagnets = site["metadataMagnets"] as? Bool == true
    rankingOnly = site["rankingOnly"] as? Bool
    metadata = site["metadata"] as? Bool
    rankingCategories = site["rankingCategories"] as? [String] ?? []
    reverseOnly = site["reverseOnly"] as? Bool
    if let feed = site["entryFeed"] as? [String: Any], let key = feed["key"] as? String {
      var defaults: [String: Any] = [:]
      for option in feed["options"] as? [[String: Any]] ?? [] {
        if let key = option["key"] as? String { defaults[key] = option["default"] }
      }
      entryFeed = Feed(key: key, defaults: try JSONSerialization.data(withJSONObject: defaults))
    } else {
      entryFeed = nil
    }
  }
}

public struct DetailSearchTag: Hashable, Sendable, Decodable {
  public let name: String
  public var namespace = ""
  public let keyword: String
  public let filters: [String: PluginOptionValue]
  private enum Keys: String, CodingKey { case name, keyword, filters }

  public init(name: String, keyword: String? = nil, filters: [String: PluginOptionValue] = [:]) {
    self.name = name
    self.keyword = keyword ?? name
    self.filters = filters
  }

  public init(from decoder: Decoder) throws {
    if let text = try? decoder.singleValueContainer().decode(String.self) {
      self.init(name: text)
    } else {
      let values = try decoder.container(keyedBy: Keys.self)
      self.init(name: try values.decode(String.self, forKey: .name),
        keyword: try values.decodeIfPresent(String.self, forKey: .keyword),
        filters: try values.decodeIfPresent([String: PluginOptionValue].self, forKey: .filters) ?? [:])
    }
  }
}

extension ProgressSession {
  public func tagDictionary(source: String, locale: String) async throws -> SearchDictionary? {
    return try await run { store, _ in
      guard let bytes = try store.installedDictionary(source: source, locale: locale) else { return nil }
      return try SearchDictionary(bytes: bytes, source: source, locale: locale)
    }
  }

  public func translateTag(_ name: String, locale: String, library: SourceLibrary) async throws -> String {
    let root = directory
    let target = ["zh-Hans":"zh-CN","zh-Hant":"zh-TW"][locale] ?? locale
    return try await run { _, request in
      try library.service(directory: root, request: request).translateText(text: name, target: target, request: request)
    }
  }

  static func translationSegments(_ text: String) -> [String] {
    var parts: [String] = []
    var part = String.UnicodeScalarView()
    var units = 0
    for scalar in text.unicodeScalars {
      let width = scalar.value > 0xffff ? 2 : 1
      if units + width > 1000 { parts.append(String(part)); part = String.UnicodeScalarView(); units = 0 }
      part.append(scalar); units += width
    }
    if !part.isEmpty { parts.append(String(part)) }
    return parts
  }

  public func translateVisibleText(_ text: String, locale: String, library: SourceLibrary) async throws -> String {
    var translated = ""
    for chunk in Self.translationSegments(text) {
      try Task.checkCancellation()
      if chunk.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { translated += chunk }
      else { translated += try await translateTag(chunk, locale: locale, library: library) }
    }
    return translated
  }

  public func blockTag(_ value: String) async throws {
    try await run { store, _ in _ = try store.addBlockedTag(tag: value) }
  }

  public func subscribeToTag(_ tag: DetailSearchTag, source: String, library: SourceLibrary) async throws {
    struct Filter: Encodable { let keyword: String; let filters: [String: PluginOptionValue] }
    let encoder = JSONEncoder()
    encoder.outputFormatting = .sortedKeys
    let input = try encoder.encode(Filter(keyword: tag.keyword, filters: tag.filters))
    _ = try await saveSubscription(library, original: nil, source: source, dimension: "filter",
      input: String(decoding: input, as: UTF8.self), label: tag.name)
  }
}

private struct SiteWorkTag: Decodable, Sendable {
  let namespace: String
  let entries: [DetailSearchTag]
  private enum Keys: String, CodingKey { case namespace, tags }
  init(from decoder: Decoder) throws {
    if let flat = try? decoder.singleValueContainer().decode(String.self) {
      namespace = ""
      entries = [DetailSearchTag(name: flat)]
    } else {
      let group = try decoder.container(keyedBy: Keys.self)
      namespace = try group.decodeIfPresent(String.self, forKey: .namespace) ?? ""
      entries = try group.decode([DetailSearchTag].self, forKey: .tags)
    }
  }
}

public enum SiteArticleBlock: Decodable, Sendable {
  case text(String)
  case image(String)
  case video(id: String, preview: String?)

  private enum Keys: String, CodingKey { case type, text, url, id, preview }

  public init(from decoder: Decoder) throws {
    let block = try decoder.container(keyedBy: Keys.self)
    switch try block.decode(String.self, forKey: .type) {
    case "text": self = .text(try block.decode(String.self, forKey: .text))
    case "image": self = .image(try block.decode(String.self, forKey: .url))
    case "video":
      let id = try block.decode(String.self, forKey: .id)
      guard !id.isEmpty else { throw SiteReadError.malformed }
      self = .video(id: id, preview: try block.decodeIfPresent(String.self, forKey: .preview))
    default: throw SiteReadError.malformed
    }
  }

  public var isMedia: Bool {
    if case .text = self { return false }
    return true
  }
}

public struct AuthorSearch: Decodable, Sendable {
  public let keyword: String?
  public let filters: [String: PluginOptionValue]?
  public let url: String?
}

public enum SiteLinkTarget: Sendable {
  case work(InstalledSite, String)
  case search(InstalledSite, URL)
  case authorPlaylist(InstalledSite, URL)
  case external(URL)
}

public struct SiteThumbnail: Decodable, Hashable, Sendable {
  public let url: String
  public let index: Int?
  public let offsetX, offsetY, width, height: Double?

  private enum Keys: String, CodingKey { case url, index, offsetX, offsetY, width, height }
  public init(from decoder: Decoder) throws {
    if let address = try? decoder.singleValueContainer().decode(String.self) {
      url = address
      index = nil
      offsetX = nil; offsetY = nil; width = nil; height = nil
    } else {
      let value = try decoder.container(keyedBy: Keys.self)
      url = try value.decode(String.self, forKey: .url)
      index = try value.decodeIfPresent(Int.self, forKey: .index)
      offsetX = try value.decodeIfPresent(Double.self, forKey: .offsetX)
      offsetY = try value.decodeIfPresent(Double.self, forKey: .offsetY)
      width = try value.decodeIfPresent(Double.self, forKey: .width)
      height = try value.decodeIfPresent(Double.self, forKey: .height)
    }
  }
}

public struct SiteThumbnailPage: Decodable, Sendable {
  public let thumbnails: [SiteThumbnail]
  public let hasNext: Bool?
}

private struct VoiceUploadLabel: Decodable, Sendable {
  let text:String?
  init(from decoder:Decoder)throws {
    let c=try decoder.singleValueContainer()
    if let s=try? c.decode(String.self){text=s.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty ? nil:s}
    else if let n=try? c.decode(Decimal.self){text=NSDecimalNumber(decimal:n).stringValue}
    else{text=nil}
  }
}

private struct FlexibleDoubleValue: Decodable, Sendable {
  let value: Double?
  init(from decoder: Decoder) throws {
    let c = try decoder.singleValueContainer()
    if let d = try? c.decode(Double.self), d.isFinite { value = d }
    else if let i = try? c.decode(Int64.self) { value = Double(i) }
    else if let s = try? c.decode(String.self), let d = Double(s.trimmingCharacters(in: .whitespacesAndNewlines)), d.isFinite { value = d }
    else { value = nil }
  }
}

private struct FlexibleIntValue: Decodable, Sendable {
  let value: Int?
  init(from decoder: Decoder) throws {
    let c = try decoder.singleValueContainer()
    if let i = try? c.decode(Int.self) { value = i }
    else if let i64 = try? c.decode(Int64.self), let i = Int(exactly: i64) { value = i }
    else if let d = try? c.decode(Double.self), d.isFinite, d >= Double(Int.min), d <= Double(Int.max) { value = Int(d.rounded()) }
    else if let s = try? c.decode(String.self), let i = Int(s.trimmingCharacters(in: .whitespacesAndNewlines)) { value = i }
    else { value = nil }
  }
}

public struct SiteWork: Decodable, Identifiable, Sendable {
  public struct Chapter: Decodable, Identifiable, Sendable {
    public let id: String
    public let title: String?
  }
  public let id: String
  public let title: String
  public let subtitle: String?
  public let description: String?
  private let uploadLabel:VoiceUploadLabel?
  private let dateLabel:VoiceUploadLabel?
  public var uploaded:String? { uploadLabel?.text ?? dateLabel?.text }
  private let rawCoverAspect: FlexibleDoubleValue?
  public var coverAspect: Double? { rawCoverAspect?.value.flatMap { $0.isFinite && $0 > 0 ? $0 : nil } }
  private let rawDuration: VoiceUploadLabel?
  public var duration: String? { rawDuration?.text }
  private let rawPageCount: FlexibleIntValue?
  public var pageCount: Int? { rawPageCount?.value.flatMap { $0 > 0 ? $0 : nil } }
  private let rawRating: FlexibleDoubleValue?
  public var rating: Double? { rawRating?.value.flatMap { $0.isFinite && $0 > 0 ? $0 : nil } }
  private let rawViews: FlexibleIntValue?
  public var views: Int? { rawViews?.value.flatMap { $0 >= 0 ? $0 : nil } }
  public let badge: String?
  public let badgeColor: String?
  public let language: String?
  public let mediaKind: String?
  public let coverBlurred: Bool?
  public fileprivate(set) var allowsComments = true
  public fileprivate(set) var recommendations: [SiteWork] = []
  public fileprivate(set) var commentURL: String?
  public let cover: String?
  private let tagGroups: [SiteWorkTag]?
  public var tags: [String]? {
    tagGroups?.flatMap { group in group.entries.map { group.namespace.isEmpty ? $0.name : group.namespace + ":" + $0.name } }
  }
  public var searchTags: [DetailSearchTag] {
    tagGroups?.flatMap { group in group.entries.map { entry in
      var tag = entry
      tag.namespace = group.namespace
      return tag
    } } ?? []
  }
  public let authors: [String]?
  public let authorSearch: AuthorSearch?
  public let workCode: String?
  public let editions: [String]?
  public fileprivate(set) var variants: [SiteWork] = []
  public let chapters: [Chapter]?
  public let chaptersComplete: Bool?
  public let thumbnails: [SiteThumbnail]?
  public let thumbnailsTotal: Int?
  public let singleChapterId: String?
  public let voiceRoot: VoiceNode?
  public let voiceMediaForm: String?
  public let voiceLanguageStatus:String?
  public func matchesVoiceFilters(form:String,language:String) -> Bool {
    let kind=voiceMediaForm.flatMap{["audioOnly","videoOnly","mixed"].contains($0) ? $0:nil} ?? "unknown"
    let lang=voiceLanguageStatus.flatMap{["chineseSpoken","chineseSubtitled","foreignOriginal"].contains($0) ? $0:nil} ?? "unknown"
    return (form=="all" || form==kind) && (language=="all" || language==lang)
  }
  let voiceTrackKinds: [String: String]?
  let voiceSubtitles: [String: [String]]?
  fileprivate var listingSource: String?
  fileprivate var listingData: Data?
  fileprivate var summary: Data?
  fileprivate var bodyData: Data?
  var subscriptionPost = false

  func listingField(_ name: String) -> Any? {
    guard let listingData, let row = try? JSONSerialization.jsonObject(with: listingData) as? [String: Any] else { return nil }
    return row[name]
  }

  public func articleBlocks() throws -> [SiteArticleBlock] {
    guard let bodyData else { throw SiteReadError.malformed }
    let blocks = try JSONDecoder().decode([SiteArticleBlock].self, from: bodyData)
    guard !blocks.isEmpty else { throw SiteReadError.malformed }
    return blocks
  }
  private enum CodingKeys: String, CodingKey {
    case id, title, subtitle, description, cover, chapters, chaptersComplete, singleChapterId
    case uploadLabel = "uploaded"
    case dateLabel = "date"
    case rawCoverAspect = "coverAspect"
    case rawDuration = "duration"
    case rawPageCount = "pages"
    case rawRating = "rating"
    case rawViews = "views"
    case badge, badgeColor, language, mediaKind, coverBlurred
    case tagGroups = "tags"
    case workCode, editions, authors, authorSearch
    case thumbnails, thumbnailsTotal
    case voiceRoot, voiceMediaForm, voiceTrackKinds, voiceSubtitles, voiceLanguageStatus
  }
}

public struct SiteWorkPage: Sendable {
  public struct Section: Sendable, Identifiable {
    public let id: String
    public let title: String
    public let items: [SiteWork]
    public init(id: String, title: String, items: [SiteWork]) {
      self.id = id
      self.title = title
      self.items = items
    }
  }
  public let items: [SiteWork]
  public let hasNext: Bool
  public let cursor: String?
  public let receivedCount: Int
  public let total: Int?
  public let sections: [Section]

  public init(items: [SiteWork], hasNext: Bool, cursor: String?, receivedCount: Int,
              total: Int? = nil, sections: [Section] = []) {
    self.items = items
    self.hasNext = hasNext
    self.cursor = cursor
    self.receivedCount = receivedCount
    self.total = total
    self.sections = sections
  }
}

public enum SiteReadError: Error {
  case confirmation(ManualRead)
  case malformed
}

extension OnlineGame {
  /// v0.15.4 的 WebKit Profile 使用 SHA-256 的前 128 位，不设置 UUID 版本位。
  public var websiteDataIdentifier: UUID? {
    let name = profileName()
    let prefix = "park_game_"
    guard name.hasPrefix(prefix) else { return nil }
    let digest = name.dropFirst(prefix.count)
    guard digest.count == 64, digest.allSatisfy({ "0123456789abcdef".contains($0) }) else {
      return nil
    }
    let chars = Array(digest.prefix(32))
    let groups = [0..<8, 8..<12, 12..<16, 16..<20, 20..<32]
    return UUID(uuidString: groups.map { String(chars[$0]) }.joined(separator: "-"))
  }
}

extension ProgressSession {
  public func htmlGame(_ library: SourceLibrary, source: String, work: String) async throws
    -> OnlineGame
  {
    let root = directory
    return try await run { _, request in
      let game = try library.service(directory: root, request: request).onlineGame(
        source: source, work: work, request: request)
      guard game.player() == nil else { throw SourceFailure.Unsupported }
      return game
    }
  }

  public func playbackConfirmation(_ library: SourceLibrary, source: String) async throws -> PlaybackConfirmation {
    let root = directory
    return try await run { _, request in
      try library.service(directory: root, request: request).playbackConfirmation(source: source, request: request)
    }
  }

  public func videoChoices(_ library: SourceLibrary, key: ChapterKey) async throws -> VideoLines {
    let root = directory
    return try await run { _, request in
      do {
        return try library.service(directory: root, request: request).videoLines(
          source: key.source, work: key.workId, chapter: key.chapterId, request: request)
      } catch SourceFailure.ConfirmationRequired {
        if let page = request.takePlaybackConfirmation() { throw PlaybackPageError(page: page) }
        throw SourceFailure.ConfirmationRequired
      }
    }
  }

  public func stream(_ choices: VideoLines, index: Int32) async throws -> PlaybackSession {
    try await run { _, request in try choices.play(index: index, request: request) }
  }

  public func comicPages(_ library: SourceLibrary, key: ChapterKey) async throws -> ChapterImages {
    let root = directory
    return try await run { store, request in
      let cache = try FileManager.default.url(for: .cachesDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
      do { return try store.chapterImages(key: key, cacheDirectory: cache.path) }
      catch StorageError.UnavailableDownload {
        return try library.service(directory: root, request: request).comicChapter(
          store: store, key: key, request: request)
      }
    }
  }

  public func siteThumbnails(_ library: SourceLibrary, site: String, work: String, page: Int,
    confirmation: ManualRead? = nil) async throws -> SiteThumbnailPage {
    let arguments = try JSONSerialization.data(withJSONObject: [work, page])
    let raw = try await siteRead(library, site: site, method: .thumbnails,
      arguments: String(decoding: arguments, as: UTF8.self), confirmation: confirmation)
    return try JSONDecoder().decode(SiteThumbnailPage.self, from: Data(raw.utf8))
  }

  public func sourceNovel(_ library: SourceLibrary, key: ChapterKey, locale: String, engine: String)
    async throws -> NovelDocument
  {
    let root = directory
    return try await run { store, request in
      try library.service(directory: root, request: request).novelChapter(
        store: store, key: key, locale: locale, engine: engine, request: request)
    }
  }

  public func openSiteWork(
    _ library: SourceLibrary, site: InstalledSite, item: SiteWork, incognito: Bool,
    favorite: Bool? = nil, categories: [Int64]? = nil
  ) async throws -> LibraryWork {
    let root = directory
    let work = try await run { store, request in
      let service = try library.service(directory: root, request: request)
      let raw = try service.sourceManifest(source: site.key, request: request)
      guard let manifest = try JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
        let siteMedia = manifest["type"] as? String, let domain = manifest["category"] as? String,
        let capabilities = manifest["capabilities"] as? [String: Any]
      else { throw SiteReadError.malformed }
      let media = item.subscriptionPost ? "article" : siteMedia
      let readable =
        (media == "novel" && capabilities["textChapter"] as? Bool == true)
        || (media == "comic" && capabilities["chapter"] as? Bool == true)
        || (media == "video" && domain != "live"
          && (capabilities["videos"] as? Bool == true || capabilities["webVideo"] as? Bool == true))
      var chapters: [OfflineChapter] = []
      if readable {
        chapters = (item.chapters ?? []).filter { !$0.id.isEmpty }.map {
          OfflineChapter(id: $0.id, title: $0.title ?? item.title)
        }
        if chapters.isEmpty && (item.chapters == nil || media == "video") {
          chapters = [
            OfflineChapter(
              id: item.singleChapterId.flatMap { $0.isEmpty ? nil : $0 } ?? "_", title: item.title)
          ]
        }
      }
      let starred: Bool
      if incognito && favorite == nil {
        starred = try store.isFavorite(source: site.key, work: item.id)
      } else {
        var summary =
          try item.summary.flatMap { try JSONSerialization.jsonObject(with: $0) as? [String: Any] }
          ?? [:]
        summary["id"] = item.id
        summary["title"] = item.title
        if summary["mediaKind"] == nil { summary["mediaKind"] = media }
        if summary["contentDomain"] == nil { summary["contentDomain"] = domain }
        let json = String(
          decoding: try JSONSerialization.data(withJSONObject: summary), as: UTF8.self)
        if let categories, favorite == true {
          starred = try store.favoriteWithCategories(source: site.key, summary: json, categories: categories)
        } else {
          starred = try store.saveWorkSummary(source: site.key, summary: json, favorite: favorite)
        }
      }
      return LibraryWork(
        downloaded: false, invalidDownload: false, pendingDeletion: nil, downloadStatus: nil,
        readerMode: nil,
        media: media, source: site.key, workId: item.id, title: item.title, categoryNames: [],
        favorite: starred,
        historyMs: nil, historyChapter: nil, historyPage: 0, chapters: chapters,
        contentDomain: domain, itemKind: media)
    }
    if favorite != nil { await Self.favoritesChanged([work.libraryID]) }
    return work
  }
  public func lastReadChapter(source: String, work: String) async throws -> String? {
    try await run { store, _ in try store.lastReadChapter(source: source, work: work) }
  }

  public func migrateFavorite(from work: LibraryWork, to site: InstalledSite,
                             item: SiteWork, categories: Bool, progress: Bool, remove: Bool) async throws -> Bool {
    guard site.key != work.source, site.mediaType == work.media, let domain = site.category,
          let data = item.summary, !item.title.isEmpty else { throw SiteReadError.malformed }
    var summary = try JSONSerialization.jsonObject(with: data) as? [String: Any] ?? [:]
    summary["id"] = item.id
    summary["title"] = item.title
    summary["mediaKind"] = work.media
    summary["contentDomain"] = domain
    summary["chapters"] = item.chapters?.map { ["id": $0.id, "title": $0.title ?? $0.id] }
    summary["chaptersComplete"] = item.chaptersComplete
    let json = String(decoding: try JSONSerialization.data(withJSONObject: summary), as: UTF8.self)
    let removed = try await run { store, _ in
      try store.migrateFavorite(fromSource: work.source, fromId: work.workId, toSource: site.key,
        detailJson: json, categories: categories, progress: progress, remove: remove)
    }
    await Self.favoritesChanged([work.libraryID, LibraryWorkID(source: site.key, work: item.id)])
    return removed
  }
  public func sites(_ library: SourceLibrary) async throws -> [InstalledSite] {
    try await installedSites(library).filter(\.isBrowsableSite)
  }

  public func librarySourceKinds(_ library: SourceLibrary, sources: Set<String>) async throws -> [String: String] {
    let root = directory
    return try await run { _, request in
      let service = try library.service(directory: root, request: request)
      return try service.librarySourceKinds(keys: sources.sorted(), request: request)
    }
  }

  public struct ManagedSite: Identifiable, Sendable {
    public let id: String
    public let name: String
    public let enabled: Bool
    public let thirdParty: Bool
    fileprivate let record: String
  }

  public func managedSites(_ library: SourceLibrary) async throws -> [ManagedSite] {
    let root = directory
    return try await run { _, request in
      let service = try library.service(directory: root, request: request)
      let json = try service.pluginRegistry(request: request)
      guard let registry = try JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any],
            let rows = registry["sources"] as? [[String: Any]] else { throw SiteReadError.malformed }
      var names = Dictionary(uniqueKeysWithValues: try library.bundledSites())
      let available = try service.discoverySources(request: request)
      if let items = try JSONSerialization.jsonObject(with: Data(available.utf8)) as? [[String: Any]] {
        for item in items {
          if let key = item["key"] as? String, let name = item["name"] as? String { names[key] = name }
        }
      }
      return try rows.sorted { ($0["order"] as? Int ?? 0) < ($1["order"] as? Int ?? 0) }.map { row in
        guard let key = row["key"] as? String else { throw SiteReadError.malformed }
        let origin = row["origin"] as? String ?? "builtin"
        let data = try JSONSerialization.data(withJSONObject: row)
        return ManagedSite(id: key, name: names[key] ?? key, enabled: row["enabled"] as? Bool ?? true,
                           thirdParty: origin != "official" && origin != "builtin",
                           record: String(decoding: data, as: UTF8.self))
      }
    }
  }

  public func moveSite(_ library: SourceLibrary, key: String, anchor: String, after: Bool) async throws {
    let root = directory
    try await run { _, request in
      try library.service(directory: root, request: request).movePlugin(key: key, anchor: anchor, after: after, request: request)
    }
  }

  public func setSiteEnabled(_ library: SourceLibrary, key: String, enabled: Bool) async throws {
    let root = directory
    try await run { _, request in
      try library.service(directory: root, request: request).setPluginEnabled(key: key, enabled: enabled, request: request)
    }
  }

  #if os(macOS) || os(iOS)
  public struct SiteUpdate: Identifiable, @unchecked Sendable {
    public let id, name, version, host: String
    public let thirdParty: Bool
    fileprivate let change: PluginChange
  }

  public struct RepositorySite: Identifiable, Decodable, Sendable {
    public var id: String { url }
    public let name, url, repositoryUrl: String
    public let key, version, sha256, linkVersion: String?
  }

  private var pluginClientVersion: String {
    get throws {
      guard let app = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String
        else { throw SiteReadError.malformed }
      return app
    }
  }

  public func siteUpdates(_ library: SourceLibrary) async throws -> ([SiteUpdate], Bool) {
    let root = directory, app = try pluginClientVersion
    return try await run { _, request in
      let service = try library.service(directory: root, request: request)
      let changes = try service.checkAllPluginUpdates(app: app, request: request)
      let items = try changes.items().compactMap { change -> SiteUpdate? in
        struct Entry: Decodable { let key, version, url: String; let name: String? }
        struct Existing: Decodable { let origin: String? }
        struct Change: Decodable { let entry: Entry?; let existing: Existing }
        let info = try JSONDecoder().decode(Change.self, from: Data(change.description().utf8))
        guard let entry = info.entry else { return nil }
        return SiteUpdate(id: entry.key, name: entry.name ?? entry.key, version: entry.version,
                          host: URL(string: entry.url)?.host ?? "", thirdParty: info.existing.origin == "url", change: change)
      }
      return (items, changes.incomplete())
    }
  }

  public func installUpdate(_ library: SourceLibrary, update: SiteUpdate) async throws {
    let root = directory, app = try pluginClientVersion
    try await run { _, request in
      let service = try library.service(directory: root, request: request)
      let offer = try service.previewPluginChange(change: update.change, app: app, request: request)
      try service.confirmPlugin(offer: offer, browser: SiteCookieRecovery(), request: request)
    }
  }

  public func repositorySites(_ library: SourceLibrary, address: String) async throws -> [RepositorySite] {
    let root = directory
    return try await run { _, request in
      let service = try library.service(directory: root, request: request)
      let json = try service.pluginRepository(address: address, request: request)
      return try JSONDecoder().decode([RepositorySite].self, from: Data(json.utf8))
    }
  }

  public func linkSites(_ library: SourceLibrary, address: String, keys: [String]) async throws {
    let root = directory
    try await run { _, request in
      let service = try library.service(directory: root, request: request)
      try service.linkPluginRepository(address: address, keys: keys, request: request)
    }
  }

  public struct SiteReview: Identifiable, @unchecked Sendable {
    public let id, name, version, host: String
    public let domains: [String]
    fileprivate let offer: PluginOffer
    fileprivate let root: URL
  }

  public func previewSite(_ library: SourceLibrary, site: RepositorySite) async throws -> SiteReview {
    let root = directory, app = try pluginClientVersion
    return try await run { _, request in
      let service = try library.service(directory: root, request: request)
      let offer = try service.previewRepositoryPlugin(url: site.url, expectedSha256: site.sha256,
        repositoryUrl: site.repositoryUrl, expectedKey: site.key, app: app, request: request)
      struct Manifest: Decodable { let key, name, version: String; let domains: [String]? }
      struct Detail: Decodable { let manifest: Manifest }
      let manifest = try JSONDecoder().decode(Detail.self, from: Data(offer.description().utf8)).manifest
      guard site.version == nil || site.version == manifest.version else { throw SiteReadError.malformed }
      return SiteReview(id: manifest.key, name: manifest.name, version: manifest.version,
                        host: URL(string: site.url)?.host ?? "", domains: manifest.domains ?? [], offer: offer, root: root)
    }
  }

  public func installSite(_ library: SourceLibrary, review: SiteReview) async throws {
    let root = directory
    guard review.root == root else { throw SiteReadError.malformed }
    try await run { _, request in
      let service = try library.service(directory: root, request: request)
      try service.confirmPlugin(offer: review.offer, browser: SiteCookieRecovery(), request: request)
    }
  }

  public func editSites(_ library: SourceLibrary, sites: [ManagedSite], action: String, category: String?) async throws {
    let root = directory, app = try pluginClientVersion
    try await run { _, request in
      let service = try library.service(directory: root, request: request)
      if action == "uninstall" {
        for site in sites where site.thirdParty {
          let offer = try service.previewInstalledPlugin(expected: site.record, action: action, bundled: nil, app: app, request: request)
          try service.confirmPlugin(offer: offer, browser: SiteCookieRecovery(), request: request)
        }
      } else {
        try service.editPlugins(keys: sites.map(\.id), action: action, category: category, request: request)
      }
    }
  }

  public func clearCookies(_ library: SourceLibrary, source: String) async throws {
    let root = directory
    try await run { _, request in
      let service = try library.service(directory: root, request: request)
      try service.clearSiteCookies(key: source, browser: SiteCookieRecovery(), request: request)
    }
    try await SiteBrowserCookies.clear(source)
  }
  #endif

  public func restoreSiteOrder(_ library: SourceLibrary) async throws {
    let root = directory
    try await run { _, request in
      let keys = try library.bundledSites().map { $0.0 }
      try library.service(directory: root, request: request).resetPluginOrder(bundled: keys, request: request)
    }
  }

  public func installedSites(_ library: SourceLibrary) async throws -> [InstalledSite] {
    let root = directory
    return try await run { _, request in
      let service = try library.service(directory: root, request: request)
      let value = try service.discoverySources(request: request)
      guard let rows = try JSONSerialization.jsonObject(with: Data(value.utf8)) as? [[String: Any]]
      else { throw SiteReadError.malformed }
      return try rows.map(InstalledSite.init)
    }
  }

  /// 使用本地已安装源的声明做链接/编号识别；不向输入地址发送请求。
  public func recognizedSearchWorks(_ library:SourceLibrary,keyword:String,category:String?,linksOnly:Bool)async throws->[(InstalledSite,String)]{
    guard !keyword.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty,keyword.utf8.count<=32768 else{return []}
    let root=directory
    return try await run {_,request in
      let raw=try library.service(directory:root,request:request).discoverySources(request:request)
      guard let rows=try JSONSerialization.jsonObject(with:Data(raw.utf8)) as? [[String:Any]] else{throw SiteReadError.malformed}
      var sites=[String:InstalledSite]()
      for row in rows where row["enabled"] as? Bool != false{
        let site=try InstalledSite(row);sites[site.id]=site
      }
      return searchWorkRefs(catalog:raw,query:keyword,domain:category ?? "",linksOnly:linksOnly).compactMap{ref in sites[ref.source].map{($0,ref.id)}}
    }
  }

  func siteRead(
    _ library: SourceLibrary, site: String, method: BrowseMethod, arguments: String,
    confirmation: ManualRead?
  ) async throws -> String {
    let root = directory
    let stage: AppleReadStage = confirmation == nil ? .read : .retry
    await AppleRuntimeDiagnostics.shared.record(root, stage: stage, outcome: .started)
    do {
      let raw: String = try await run { _, request in
      if let confirmation { return try confirmation.readAgain(request: request) }
      let service = try library.service(directory: root, request: request)
      let response = try service.browse(
        source: site, method: method, arguments: arguments, request: request)
      if let content = response.content { return content }
      if let page = response.confirmation { throw SiteReadError.confirmation(page) }
      throw SiteReadError.malformed
      }
      await AppleRuntimeDiagnostics.shared.record(root, stage: stage, outcome: .success)
      return raw
    } catch {
      await AppleRuntimeDiagnostics.shared.record(root, stage: stage, outcome: AppleReadOutcome(error:error))
      throw error
    }
  }

  public func contentLink(_ library: SourceLibrary, source: InstalledSite, address: String,
    confirmation: ManualRead? = nil) async throws -> SiteLinkTarget {
    func webURL(_ value: String) -> URL? {
      guard let url = URL(string: value), ["http", "https"].contains(url.scheme?.lowercased() ?? ""),
            url.host != nil, url.user == nil, url.password == nil else { return nil }
      return url
    }
    guard let url = webURL(address) else { throw SiteReadError.malformed }
    let sites = try await installedSites(library)
    let root = directory
    for site in [source] + sites.filter({ $0.key != source.key }) {
      let data = try await run { _, request in
        try library.service(directory: root, request: request).sourceManifest(source: site.key, request: request)
      }
      guard let manifest = try JSONSerialization.jsonObject(with: Data(data.utf8)) as? [String: Any],
            let domains = manifest["domains"] as? [String] else { continue }
      func owns(_ link: URL) -> Bool {
        guard let host = link.host?.lowercased(), link.scheme?.lowercased() == "https", (link.port ?? 443) == 443 else { return false }
        return domains.contains { domain in
          let name = domain.lowercased()
          return !name.isEmpty && (host == name || host.hasSuffix("." + name))
        }
      }
      guard owns(url) else { continue }
      let capabilities = manifest["capabilities"] as? [String: Any]
      if capabilities?["resolveContentLink"] as? Bool == true {
        let args = String(decoding: try JSONEncoder().encode([address]), as: UTF8.self)
        let data = try await siteRead(library, site: site.key, method: .resolveContentLink, arguments: args, confirmation: confirmation)
        guard let row = try JSONSerialization.jsonObject(with: Data(data.utf8), options: .fragmentsAllowed) as? [String: Any] else { continue }
        switch row["type"] as? String {
        case "work":
          if let id = row["id"] as? String, !id.isEmpty, id.utf8.count <= 8192 { return .work(site, id) }
        case "search", "external":
          if let value = row["url"] as? String, let result = webURL(value), owns(result) {
            if row["type"] as? String == "external" { return .external(result) }
            if capabilities?["searchLink"] as? Bool == true {
              if row["authorPlaylist"] as? Bool == true, site.nativeVideo { return .authorPlaylist(site, result) }
              return .search(site, result)
            }
          }
        default: break
        }
      } else if site.detail {
        for pattern in manifest["linkPatterns"] as? [String] ?? [] {
          guard let regex = try? NSRegularExpression(pattern: pattern),
                let hit = regex.firstMatch(in: address, range: NSRange(address.startIndex..., in: address)),
                let range = Range(hit.range(at: hit.numberOfRanges > 1 ? 1 : 0), in: address), !range.isEmpty else { continue }
          return .work(site, String(address[range]))
        }
      }
    }
    return .external(url)
  }

  private func checkedReference(_ value: String) throws -> String {
    guard !value.isEmpty, value.count <= 4096, !value.unicodeScalars.contains(where: { $0.value < 32 })
    else { throw SiteReadError.malformed }
    return value
  }

  public func randomReference(_ library: SourceLibrary, site: InstalledSite,
    confirmation: ManualRead? = nil) async throws -> String {
    guard site.random else { throw SiteReadError.malformed }
    let raw = try await siteRead(library, site: site.key, method: .random, arguments: "[{}]", confirmation: confirmation)
    let data = Data(raw.utf8)
    let id: String
    if let text = try? JSONDecoder().decode(String.self, from: data) { id = text }
    else { id = String(try JSONDecoder().decode(Int64.self, from: data)) }
    return try checkedReference(id)
  }

  public func resolveWorkReference(_ library: SourceLibrary, site: InstalledSite, reference: String,
    confirmation: ManualRead? = nil) async throws -> String {
    guard site.resolveLink else { return reference }
    let args = String(decoding: try JSONEncoder().encode([reference]), as: UTF8.self)
    let target = try await siteRead(library, site: site.key, method: .resolveLink, arguments: args, confirmation: confirmation)
    return try checkedReference(JSONDecoder().decode(String.self, from: Data(target.utf8)))
  }

  public func sitePage(
    _ library: SourceLibrary, site: InstalledSite, keyword: String, page: Int, cursor: String?,
    feedKey: String? = nil, values: [String: PluginOptionValue]? = nil, filterSearch: Bool = false, link: URL? = nil, referenceDomain: String? = nil,
    common: [String: [String: PluginOptionValue]] = [:], confirmation: ManualRead? = nil, revealBlocked: Bool = false
  ) async throws -> SiteWorkPage {
    try await readSitePage(library,site:site,keyword:keyword,page:page,cursor:cursor,feedKey:feedKey,values:values,filterSearch:filterSearch,link:link,referenceDomain:referenceDomain,common:common,confirmation:confirmation,revealBlocked:revealBlocked && site.category == "shortvideo")
  }

  func readSitePage(
    _ library: SourceLibrary, site: InstalledSite, keyword: String, page: Int, cursor: String?,
    feedKey: String? = nil, values: [String: PluginOptionValue]? = nil, filterSearch: Bool = false, link: URL? = nil, referenceDomain: String? = nil,
    common: [String: [String: PluginOptionValue]] = [:], confirmation: ManualRead? = nil, revealBlocked: Bool, strictCursor:Bool=false
  ) async throws -> SiteWorkPage {
    var request: [String: Any] = ["page": page]
    if let cursor { request["cursor"] = cursor }
    request["common"] = try JSONSerialization.jsonObject(with: JSONEncoder().encode(common))
    let options = try values.map { try JSONSerialization.jsonObject(with: JSONEncoder().encode($0)) }
    let args: [Any]
    let method: BrowseMethod
    if let referenceDomain, !keyword.isEmpty, site.search != true, site.metadataSearch {
      let arguments = try JSONSerialization.data(withJSONObject: [keyword, ["category": referenceDomain]])
      let raw = try await siteRead(library, site: site.key, method: .metadataSearch,
                                   arguments: String(decoding: arguments, as: UTF8.self), confirmation: confirmation)
      guard let items = try JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [[String: Any]] else {
        throw SiteReadError.malformed
      }
      let result = try JSONSerialization.data(withJSONObject: ["items": items, "hasNext": false] as [String: Any])
      return try await decodeSitePage(String(decoding: result, as: UTF8.self), source: site.key, cursor: nil, revealBlocked: revealBlocked)
    } else if let link {
      args = [link.absoluteString, request]
      method = .searchLink
    } else if !keyword.isEmpty || filterSearch, site.search == true {
      request["keyword"] = keyword
      request["filters"] = options
      args = [request]
      method = .search
    } else if let key = feedKey ?? site.entryFeed?.key {
      if let options { request["options"] = options }
      else if let feed = site.entryFeed, feed.key == key {
        request["options"] = try JSONSerialization.jsonObject(with: feed.defaults)
      }
      args = [key, request]
      method = .feed
    } else {
      throw SiteReadError.malformed
    }
    let arguments = String(
      decoding: try JSONSerialization.data(withJSONObject: args), as: UTF8.self)
    let raw = try await siteRead(
      library, site: site.key, method: method, arguments: arguments, confirmation: confirmation)
    return try await decodeSitePage(raw, source: site.key, cursor: cursor, revealBlocked: revealBlocked,strictCursor:strictCursor)
  }

  func decodeSitePage(_ raw: String, source sourceKey: String, cursor: String?, revealBlocked: Bool = false,strictCursor:Bool=false) async throws -> SiteWorkPage {
    struct Cursor: Decodable {
      let value: String
      init(from decoder: Decoder) throws {
        let field = try decoder.singleValueContainer()
        if let text = try? field.decode(String.self) {
          value = text
        } else if let integer = try? field.decode(Int64.self) {
          value = String(integer)
        } else if let unsigned = try? field.decode(UInt64.self) {
          value = String(unsigned)
        } else {
          value = String(try field.decode(Double.self))
        }
      }
    }
    struct Response: Decodable {
      let hasNext: Bool?
      let cursor: Cursor?
      let total: FlexibleIntValue?
    }
    let bytes = Data(raw.utf8)
    let result = try JSONDecoder().decode(Response.self, from: bytes)
    if strictCursor,result.hasNext==true,let next=result.cursor?.value,next==cursor {throw SiteReadError.malformed}
    guard let listing = try JSONSerialization.jsonObject(with: bytes) as? [String: Any] else {
      throw SiteReadError.malformed
    }
    let rows = listing["items"] as? [[String: Any]]
    let rawSections = listing["sections"] as? [[String: Any]]
    guard rows != nil || rawSections != nil else { throw SiteReadError.malformed }
    func decodeWork(_ fields: [String: Any]) throws -> SiteWork {
      let bytes = try JSONSerialization.data(withJSONObject: fields)
      var work = try JSONDecoder().decode(SiteWork.self, from: bytes)
      work.listingSource = sourceKey
      work.listingData = bytes
      return work
    }
    let topItems = try (rows ?? []).map(decodeWork)
    var decodedSections: [(id: String, title: String, items: [SiteWork])] = []
    if let rawSections {
      for (idx, section) in rawSections.enumerated() {
        guard let items = section["items"] as? [[String: Any]] else { throw SiteReadError.malformed }
        let title = (section["title"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        decodedSections.append((id: "\(idx):\(title)", title: title, items: try items.map(decodeWork)))
      }
    }
    let source = topItems + decodedSections.flatMap(\.items)
    let file = directory.appendingPathComponent("park/settings.json")
    let (items, sections): ([SiteWork], [SiteWorkPage.Section]) = try await run { _, _ in
      if revealBlocked {
        let grouped = decodedSections.map { SiteWorkPage.Section(id: $0.id, title: $0.title, items: $0.items) }
        return (source, grouped)
      }
      let settings: String
      do { settings = try String(contentsOf: file, encoding: .utf8) } catch let error as CocoaError
        where error.code == .fileReadNoSuchFile
      { settings = "{}" }
      let filter = try ContentFilter(settingsJson: settings)
      func visible(_ work: SiteWork) -> Bool {
        filter.workMatch(source: sourceKey, id: work.id, title: work.title, tags: work.tags ?? [], authors: work.authors ?? []) == nil
      }
      let filteredItems = source.filter(visible)
      let filteredSections = decodedSections.compactMap { section -> SiteWorkPage.Section? in
        let kept = section.items.filter(visible)
        return kept.isEmpty ? nil : SiteWorkPage.Section(id: section.id, title: section.title, items: kept)
      }
      return (filteredItems, filteredSections)
    }
    let totalCount = result.total?.value.flatMap { $0 >= 0 ? $0 : nil }
    return SiteWorkPage(
      items: items,
      hasNext: result.hasNext == true && (result.cursor == nil || result.cursor?.value != cursor),
      cursor: result.cursor?.value, receivedCount: source.count,
      total: totalCount, sections: sections)
  }

  public func siteDetail(
    _ library: SourceLibrary, site: String, id: String, preview: SiteWork? = nil,
    confirmation: ManualRead? = nil
  ) async throws -> SiteWork {
    let seed: Data?
    if let preview {
      guard preview.id == id, preview.listingSource == site else { throw SiteReadError.malformed }
      seed = preview.listingData
    } else {
      seed = try await run { store, _ in try store.storedWork(source: site, work: id).map { Data($0.utf8) } }
    }
    var arguments: [Any] = [id]
    var prior: [String: Any] = [:]
    if let seed, let object = try JSONSerialization.jsonObject(with: seed) as? [String: Any],
      object["id"] as? String == id {
      prior = object
      arguments.append(object)
    }
    let args = String(decoding: try JSONSerialization.data(withJSONObject: arguments), as: UTF8.self)
    let raw = try await siteRead(
      library, site: site, method: .detail, arguments: args, confirmation: confirmation)
    let bytes = Data(raw.utf8)
    guard var fields = try JSONSerialization.jsonObject(with: bytes) as? [String: Any],
      fields["id"] as? String == id else { throw SiteReadError.malformed }
    let keys: Set<String> = [
      "cover", "coverImages", "coverAspect", "coverBlurred", "uploaded", "tags", "authors",
      "subtitle", "mediaKind", "contentDomain", "singleChapterId", "voiceNodeType", "workCode",
      "editions", "tavernKind",
    ]
    for key in keys where fields[key] == nil || fields[key] is NSNull || fields[key] as? String == "" {
      fields[key] = prior[key]
    }
    return try await decodeSiteDetail(fields, site: site, summaryKeys: keys)
  }

  func decodeSiteDetail(_ fields: [String: Any], site: String, summaryKeys: Set<String>) async throws -> SiteWork {
    var work = try JSONDecoder().decode(SiteWork.self, from: JSONSerialization.data(withJSONObject: fields))
    guard !work.title.isEmpty else { throw SiteReadError.malformed }
    if let flag = fields["commentsAvailable"] as? NSNumber, CFGetTypeID(flag) == CFBooleanGetTypeID() {
      work.allowsComments = flag.boolValue
    }
    work.commentURL = fields["url"] as? String
    if let variants = fields["variants"] as? [[String: Any]], !variants.isEmpty {
      let page = try JSONSerialization.data(withJSONObject: ["items": variants])
      work.variants = try await decodeSitePage(String(decoding: page, as: UTF8.self), source: site, cursor: nil).items
    }
    if let related = fields["related"] as? [[String: Any]], !related.isEmpty {
      let page = try JSONSerialization.data(withJSONObject: ["items": related])
      work.recommendations = try await decodeSitePage(String(decoding: page, as: UTF8.self), source: site, cursor: nil).items
    }
    if let blocks = fields["blocks"] as? [Any] {
      work.bodyData = try JSONSerialization.data(withJSONObject: blocks)
    }
    work.summary = try JSONSerialization.data(
      withJSONObject: fields.filter { summaryKeys.contains($0.key) && !($0.value is NSNull) })
    return work
  }

  public func subscriptionPostPage(_ library: SourceLibrary, source: String, target: String, id: String,
    cursor: String?, confirmation: ManualRead?) async throws -> (work: SiteWork?, next: String?) {
    let page: [String: Any] = ["cursor": cursor.map { $0 as Any } ?? NSNull()]
    let arguments = try JSONSerialization.data(withJSONObject: [target, page] as [Any])
    let response = try await siteRead(library, site: source, method: .subscriptionPosts,
      arguments: String(decoding: arguments, as: UTF8.self), confirmation: confirmation)
    guard let batch = try JSONSerialization.jsonObject(with: Data(response.utf8)) as? [String: Any],
      let items = batch["items"] as? [[String: Any]], let hasNext = batch["hasNext"] as? Bool
    else { throw SiteReadError.malformed }
    if let post = items.first(where: { $0["id"] as? String == id }) {
      return (try await decodeSubscriptionPost(post,source:source), nil)
    }
    guard hasNext else { return (nil, nil) }
    guard let next = batch["cursor"] as? String, !next.isEmpty else { throw SiteReadError.malformed }
    return (nil, next)
  }

  func decodeSubscriptionPost(_ fields:[String:Any],source:String)async throws->SiteWork{
    var post=fields
    guard let id=post["id"] as? String,!id.isEmpty else{throw SiteReadError.malformed}
    let text = post["text"] as? String ?? ""
    if (post["title"] as? String)?.isEmpty != false {
      post["title"] = text.split(separator: "\n").first.map { String($0.prefix(120)) } ?? id
    }
    var blocks: [[String: Any]] = text.isEmpty ? [] : [["type":"text","text":text]]
    blocks.append(contentsOf:post["media"] as? [[String:Any]] ?? [])
    post["blocks"]=blocks;post["mediaKind"]="article"
    var work=try await decodeSiteDetail(post,site:source,summaryKeys:["mediaKind","cover"])
    work.subscriptionPost=true
    return work
  }

  public func siteTavernResource(_ library: SourceLibrary, site: String, item: SiteWork)
    async throws -> SourceTavernResource?
  {
    let root = directory
    return try await run { store, request in
      let service = try library.service(directory: root, request: request)
      let manifest = try service.sourceManifest(source: site, request: request)
      guard let fields = try JSONSerialization.jsonObject(with: Data(manifest.utf8)) as? [String: Any],
        let capabilities = fields["capabilities"] as? [String: Any]
      else { throw SiteReadError.malformed }
      guard fields["type"] as? String == "tavern", capabilities["tavernAsset"] as? Bool == true
      else { return nil }
      var summary = try item.summary.flatMap { try JSONSerialization.jsonObject(with: $0) as? [String: Any] } ?? [:]
      summary["title"] = item.title
      let bytes = try JSONSerialization.data(withJSONObject: summary)
      return try service.tavernResource(store: store, source: site, work: item.id,
        summary: String(decoding: bytes, as: UTF8.self), request: request)
    }
  }

  public func saveTavernResource(_ resource: SourceTavernResource) async throws {
    _ = try await run { store, _ in try resource.save(store: store) }
  }

  public func originalTavernBytes(_ resource: SourceTavernResource) async throws -> Data {
    try await run { _, _ in
      let file = try resource.originalFile(directory: FileManager.default.temporaryDirectory.path)
      return try withExtendedLifetime(file) { try Data(contentsOf: URL(fileURLWithPath: file.path())) }
    }
  }

  public func siteImage(_ library: SourceLibrary, site: String, address: String) async throws
    -> PageImage
  {
    let root = directory
    return try await run { store, request in
      let service = try library.service(directory: root, request: request)
      let images = try service.sourceImages(source: site, store: store, request: request)
      return try images.load(address: address, request: request)
    }
  }
}
