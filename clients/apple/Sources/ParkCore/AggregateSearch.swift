import Foundation
import CoreFoundation

public struct SiteQuerySuggestion: Sendable {
  public let keyword, label, subtitle: String
}

extension SiteWork {
  public var onlyPreviews: Bool {
    func marked(_ value:Any?) -> Bool {
      guard let n=value as? NSNumber,CFGetTypeID(n)==CFBooleanGetTypeID() else{return false}
      return n.boolValue
    }
    if marked(listingField("previewOnly")) {return true}
    let media=(listingField("media") as? [Any] ?? []).compactMap { $0 as? [String:Any] }
    return !media.isEmpty && media.allSatisfy { marked($0["previewOnly"]) }
  }
}

public struct SearchScope: Sendable {
  public let sites: [InstalledSite]
  public let excluded: Set<String>
  fileprivate let referenceDomains: [String: String]
}

extension ProgressSession {
  public static let searchLanguages = ["zh-CN","zh-TW","en","ja","ko","es","ru","ar"]
  public func searchTranslationTargets() async throws -> [String] {
    struct Selected: Decodable,Sendable {let translateTargets: [String]?}
    let stored=try await preferences(Selected.self).translateTargets
    return Self.searchLanguages.filter {stored?.contains($0) ?? true}
  }
  public func setSearchTranslationTargets(_ values:[String]) async throws {
    guard values.allSatisfy(Self.searchLanguages.contains) else{throw SiteReadError.malformed}
    let canonical=Self.searchLanguages.filter(values.contains)
    let raw=String(decoding:try JSONEncoder().encode(canonical),as:UTF8.self)
    try await run {store,_ in try store.savePreference(name:"translateTargets",json:raw)}
  }
  public func querySuggestions(_ library:SourceLibrary,site:InstalledSite,keyword:String,locale:String)async throws->[SiteQuerySuggestion]{
    let word=keyword.trimmingCharacters(in:.whitespacesAndNewlines)
    guard site.searchSuggestions,!word.isEmpty,word.utf8.count<=4096 else{return []}
    var dictionary:[Any]=[]
    for language in locale=="zh-Hans" ? [locale] : [locale,"zh-Hans"] {
      if let pack=try await tagDictionary(source:site.key,locale:language),
         let rows=try JSONSerialization.jsonObject(with:Data(pack.suggestions(query:word).utf8)) as? [Any],!rows.isEmpty {dictionary=rows;break}
    }
    let args=try JSONSerialization.data(withJSONObject:[word,["dictionary":dictionary]])
    let raw=try await siteRead(library,site:site.key,method:.searchSuggestions,arguments:String(decoding:args,as:UTF8.self),confirmation:nil)
    guard let rows=try JSONSerialization.jsonObject(with:Data(raw.utf8)) as? [[String:Any]] else{throw SiteReadError.malformed}
    var seen=Set<String>(),found=[SiteQuerySuggestion]()
    for row in rows {
      guard let k=row["keyword"] as? String,!k.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty,seen.insert(k).inserted else{continue}
      found.append(SiteQuerySuggestion(keyword:k,label:row["label"] as? String ?? k,subtitle:row["subtitle"] as? String ?? ""))
      if found.count==20 {break}
    }
    return found
  }
  public func suggestQueries(_ library:SourceLibrary,site:InstalledSite,keyword:String,locale:String)async throws->[String]{
    try await querySuggestions(library,site:site,keyword:keyword,locale:locale).map(\.keyword)
  }
  public func searchHistory(_ scope: [String], edit: KeywordHistoryEdit = .read) async throws -> [String] {
    try await run { store, _ in try store.keywordHistory(scope: scope, edit: edit) }
  }


  public func searchScope(_ library: SourceLibrary, category: String? = nil, preferred: String? = nil, metadataOnly: Bool = false) async throws -> SearchScope {
    struct Scope: Decodable, Sendable {
      let aggregateExcluded: [String]?
      let domainOrder: [String]?
      let homeDimension: String?
      let homeMedia: String?
    }
    let settings = try await preferences(Scope.self)
    let domains = discoveryDomains(order: settings.domainOrder ?? [],
                                   dimension: settings.homeDimension ?? "all", media: settings.homeMedia ?? "all")
    let referenceCategories = category.map { [$0] } ?? domains
    var referenceDomains = [String: String]()
    let available = try await installedSites(library).filter { site in
      if metadataOnly {
        guard site.search == true || site.metadataSearch,
              let domain = referenceCategories.first(where: { site.offersReference(in: $0) }) else { return false }
        referenceDomains[site.key] = domain
        return true
      }
      return site.search == true && site.isBrowsableSite
        && (category.map { allowed in site.category == allowed } ?? domains.contains(site.category ?? ""))
    }
    if let preferred {
      let selected = preferred == "preferred" ? available.first : available.first { $0.key == preferred }
      return SearchScope(sites: selected.map { [$0] } ?? [], excluded: [], referenceDomains: referenceDomains)
    }
    return SearchScope(sites: available, excluded: Set(settings.aggregateExcluded ?? []), referenceDomains: referenceDomains)
  }

  public func setSearchExcluded(_ keys: Set<String>) async throws {
    let json = String(decoding: try JSONEncoder().encode(keys.sorted()), as: UTF8.self)
    try await run { store, _ in try store.savePreference(name: "aggregateExcluded", json: json) }
  }
}

public struct SiteSearchSection: Identifiable, Sendable {
  public let site: InstalledSite
  public var id: String { site.key }
  public fileprivate(set) var items: [SiteWork] = []
  public fileprivate(set) var page = 0
  fileprivate var cursor: String?
  public fileprivate(set) var hasNext = true
  public fileprivate(set) var busy = true
  public fileprivate(set) var error: Error?
  public fileprivate(set) var total: Int?
}

/// 每次提交的检索词拥有独立的分页状态与请求。离开或提交新词时取消整个检索。
public actor AggregateSearch {
  private struct Lane {
    var page=0, cursor:String?, more=true, cursors=Set<String>()
  }
  private var lanes=[String:[String:Lane]]()
  public nonisolated let updates: AsyncStream<[SiteSearchSection]>
  private let publish: AsyncStream<[SiteSearchSection]>.Continuation
  private let session: ProgressSession
  private let library: SourceLibrary
  private let keyword: String
  private let words: [String]
  private let revealBlocked: Bool
  private let referenceDomains: [String: String]
  private let order: [String]
  private var rows: [String: SiteSearchSection]
  private var pending: [String]
  private var running: [String: Task<Void, Never>] = [:]
  private var closed = false

  public init(session: ProgressSession, library: SourceLibrary, keyword: String, scope: SearchScope, revealBlocked: Bool = false, translatedKeywords:[String] = []) {
    self.session = session
    self.library = library
    self.keyword = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
    var seen=Set<String>()
    words=([keyword]+translatedKeywords.prefix(8)).map{$0.trimmingCharacters(in:.whitespacesAndNewlines)}.filter{!$0.isEmpty && seen.insert($0.lowercased()).inserted}
    self.revealBlocked = revealBlocked
    referenceDomains = scope.referenceDomains
    let included = self.keyword.isEmpty ? [] : scope.sites.filter { !scope.excluded.contains($0.key) }
    order = included.map(\.key)
    pending = order
    rows = Dictionary(uniqueKeysWithValues: included.map { ($0.key, SiteSearchSection(site: $0)) })
    let channel = AsyncStream<[SiteSearchSection]>.makeStream(bufferingPolicy: .bufferingNewest(1))
    updates = channel.stream
    publish = channel.continuation
  }

  public func start() {
    send()
    schedule()
  }

  public func more(site: String) {
    guard !closed, var row = rows[site], !row.busy, row.hasNext else { return }
    row.busy = true
    row.error = nil
    rows[site] = row
    pending.append(site)
    send()
    schedule()
  }

  public func close() {
    guard !closed else { return }
    closed = true
    pending.removeAll()
    running.values.forEach { $0.cancel() }
    running.removeAll()
    publish.finish()
  }

  private func schedule() {
    while !closed && running.count < 6 && !pending.isEmpty {
      let id = pending.removeFirst()
      guard let row = rows[id] else { continue }
      running[id] = Task { await fetch(row) }
    }
  }

  private func fetch(_ previous: SiteSearchSection) async {
    var row = previous
    do {
      var nextLanes=lanes[row.id] ?? [:], pages=[[SiteWork]](),failure:Error?
      for word in words {
        var lane=nextLanes[word] ?? Lane()
        guard lane.more else{continue}
        do {
          try Task.checkCancellation()
          let next=try await session.readSitePage(library,site:row.site,keyword:word,page:lane.page+1,cursor:lane.cursor,
                                            referenceDomain:referenceDomains[row.id],revealBlocked:revealBlocked,strictCursor:true)
          if let c=next.cursor,!c.isEmpty,next.hasNext,!lane.cursors.insert(c).inserted {throw SiteReadError.malformed}
          if words.count == 1 && row.page == 0 && next.total != nil { row.total = next.total }
          lane.page+=1;lane.cursor=next.cursor;lane.more=next.hasNext;nextLanes[word]=lane;pages.append(next.items)
        }catch is CancellationError {throw CancellationError()}catch {failure=error}
      }
      if pages.isEmpty,let failure{throw failure}
      try Task.checkCancellation()
      var ids=Set(row.items.map(\.id))
      for i in 0..<(pages.map(\.count).max() ?? 0) {for group in pages where i<group.count && ids.insert(group[i].id).inserted {row.items.append(group[i])}}
      lanes[row.id]=nextLanes;row.page+=1
      row.hasNext=words.contains{ nextLanes[$0]?.more != false }
    } catch { row.error = error }
    guard !closed, !Task.isCancelled else { return }
    row.busy = false
    rows[row.id] = row
    running.removeValue(forKey: row.id)
    send()
    schedule()
  }

  private func send() {
    publish.yield(order.compactMap { rows[$0] })
  }
}
