import Foundation

public struct SiteFilterPreset: Codable, Sendable {
  public var filters: [String: PluginOptionValue]
  public var common: [String: [String: PluginOptionValue]]
  public var start: String?
  public var end: String?

  public init(filters: [String: PluginOptionValue], common: [String: [String: PluginOptionValue]],
              dates: ClosedRange<Date>?) {
    self.filters = filters
    self.common = common
    if let dates {
      let format = Self.dayFormat()
      start = format.string(from: dates.lowerBound)
      end = format.string(from: dates.upperBound)
    }
  }

  // Flutter stores local calendar days, with an optional ISO timestamp suffix.
  fileprivate static func dayFormat() -> DateFormatter {
    let formatter = DateFormatter()
    formatter.locale = Locale(identifier: "en_US_POSIX")
    formatter.calendar = Calendar(identifier: .gregorian)
    formatter.dateFormat = "yyyy-MM-dd"
    return formatter
  }

  public var dates: ClosedRange<Date>? {
    guard let start, let end else { return nil }
    let format = Self.dayFormat()
    guard let lower = format.date(from: String(start.prefix(10))),
          let upper = format.date(from: String(end.prefix(10))), lower <= upper else { return nil }
    return lower...upper
  }

  public func boundaries(_ rules: [String: SiteCommonRule]) -> [String: [String: String]] {
    var result: [String: [String: String]] = [:]
    for dimension in SiteCommonRule.dimensions {
      guard let rule = rules[dimension], let fields = common[dimension] else { continue }
      var row: [String: String] = [:]
      for key in rule.range {
        switch fields[key] {
        case .number(let n): row[key] = NSDecimalNumber(decimal: n).stringValue
        case .text(let text): row[key] = text
        default: break
        }
      }
      if case .text(let order) = fields["order"], rule.sort.contains(order) { row["order"] = order }
      if !row.isEmpty {
        var candidate = result
        candidate[dimension] = row
        if (try? SiteCommonRule.validated(candidate, rules: rules)) != nil { result = candidate }
      }
    }
    return result
  }

  @MainActor
  public func restored(source: String, feed: String?, keyword: String, definitions: [PluginOption],
                       load: (SiteFilterQuery) async throws -> [PluginOption.Choice]) async throws -> [String: PluginOptionValue] {
    var pending = definitions
    var resolved = Set<String>()
    var result: [String: PluginOptionValue] = [:]
    while let index = pending.firstIndex(where: { resolved.isSuperset(of: $0.dependsOn ?? []) }) {
      try Task.checkCancellation()
      let option = pending.remove(at: index)
      let key = option.key
      resolved.insert(key)
      guard (option.dependsOn ?? []).allSatisfy({ name in
        guard let value = result[name] else { return false }
        return value != .none && value != .text("") && value != .list([])
      }) else { continue }
      result[key] = option.defaultValue
      guard let previous = filters[key], option.secret != true, option.type != "password" else { continue }
      if previous == .none { result[key] = nil; continue }
      var choices = option.values ?? []
      if let query = SiteFilterQuery(source: source, feed: feed, keyword: keyword, option: option,
                                     values: result, definitions: definitions) {
        do { choices = try await load(query) }
        catch is CancellationError { throw CancellationError() }
        catch { try Task.checkCancellation() }
      }
      let offered = Set(choices.map(\.value))
      switch (option.type ?? "select", previous) {
      case ("number", .number(let value)):
        var n = value, integer = Decimal()
        NSDecimalRound(&integer, &n, 0, .down)
        if value >= (option.min ?? 0), option.max.map({ value <= $0 }) ?? true,
           (option.step ?? 1) < 1 || integer == value { result[key] = previous }
      case ("switch", .flag), ("text", .text): result[key] = previous
      case ("multi", .list(let values)):
        if values.allSatisfy(offered.contains) { result[key] = previous }
      case ("select", _) where offered.contains(previous): result[key] = previous
      default:
        if option.dynamic == true, let fallback = option.defaultValue, !offered.contains(fallback) {
          result[key] = nil
        }
      }
    }
    return result
  }
}

extension SiteWork {
  public static func withinDays(_ rows: [SiteWork], _ dates: ClosedRange<Date>?) -> [SiteWork] {
    guard let dates else { return rows }
    let calendar = Calendar(identifier: .gregorian)
    let format = SiteFilterPreset.dayFormat()
    return rows.filter { item in
      let value = item.listingField("date")
      if let n = value as? NSNumber {
        let seconds = abs(n.doubleValue) > 99_999_999_999 ? n.doubleValue / 1000 : n.doubleValue
        guard abs(seconds) <= 8_640_000_000_000 else { return false }
        return dates.contains(calendar.startOfDay(for: Date(timeIntervalSince1970: seconds)))
      }
      guard let raw = value as? String ?? item.uploaded,
            let date = format.date(from: String(raw.prefix(10))) else { return false }
      return dates.contains(date)
    }
  }
}

private let presetLock = NSLock()

extension ProgressSession {
  private static func presetKey(source: String, feed: String?) throws -> String {
    let encoder = JSONEncoder()
    encoder.outputFormatting = .withoutEscapingSlashes
    return String(decoding: try encoder.encode([source, feed] as [String?]), as: UTF8.self)
  }

  private static func readPresets(_ file: URL) throws -> [String: Any] {
    do {
      let data = try Data(contentsOf: file)
      guard let settings = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
        throw SiteReadError.malformed
      }
      return settings["rememberedFilters"] as? [String: Any] ?? [:]
    } catch let error as CocoaError where error.code == .fileReadNoSuchFile { return [:] }
  }

  public func filterPreset(source: String, feed: String?) async throws -> SiteFilterPreset? {
    let file = directory.appendingPathComponent("park/settings.json")
    let key = try Self.presetKey(source: source, feed: feed)
    return try await run { _, _ in
      guard let value = try Self.readPresets(file)[key] as? [String: Any] else { return nil }
      return try? JSONDecoder().decode(SiteFilterPreset.self, from: JSONSerialization.data(withJSONObject: value))
    }
  }

  public func saveFilterPreset(source: String, feed: String?, value: SiteFilterPreset?) async throws {
    let file = directory.appendingPathComponent("park/settings.json")
    let key = try Self.presetKey(source: source, feed: feed)
    try await run { store, _ in
      presetLock.lock()
      defer { presetLock.unlock() }
      var scopes = try Self.readPresets(file)
      if let value {
        scopes[key] = try JSONSerialization.jsonObject(with: JSONEncoder().encode(value))
      } else if scopes.removeValue(forKey: key) == nil { return }
      let data = try JSONSerialization.data(withJSONObject: scopes)
      try store.savePreference(name: "rememberedFilters", json: String(decoding: data, as: UTF8.self))
    }
  }
}

public struct SiteBrowseOptions: Sendable {
  public struct Feed: Decodable, Sendable, Identifiable {
    public let key: String
    public let label: String?
    public let options: [PluginOption]?
    public let commonFilters: [String: SiteCommonRule]?
    public var id: String { key }
  }

  public let feeds: [Feed]
  public let searchFilters: [PluginOption]
  public let searchCommonFilters: [String: SiteCommonRule]
  public let hasSettings: Bool
  public let browseLayout: String?
  public let brandColor: String?
  private let copy: CopyCatalog

  init(manifest: String, locale: String) throws {
    struct Fields: Decodable {
      let feeds: [Feed]?
      let searchFilters: [PluginOption]?
      let searchCommonFilters: [String: SiteCommonRule]?
      let browseLayout: String?
      let color: String?
    }
    let data = Data(manifest.utf8)
    let fields = try JSONDecoder().decode(Fields.self, from: data)
    feeds = fields.feeds ?? []
    searchFilters = fields.searchFilters ?? []
    searchCommonFilters = fields.searchCommonFilters ?? [:]
    browseLayout = fields.browseLayout
    brandColor = fields.color
    let object = try JSONSerialization.jsonObject(with: data) as? [String: Any]
    hasSettings = object?["account"] is [String: Any] || !(object?["settings"] as? [Any] ?? []).isEmpty
    let words = try object?["i18n"].map { String(decoding: try JSONSerialization.data(withJSONObject: $0), as: UTF8.self) }
    copy = try CopyCatalog(locale: locale, pluginJson: words)
  }

  public func localized(_ key: String) -> String { copy.text(key: key, params: [:]) }

  public static func defaults(_ options: [PluginOption]) -> [String: PluginOptionValue] {
    options.reduce(into: [:]) { values, option in values[option.key] = option.defaultValue }
  }

  public static func reset(_ keys: Set<String>, in options: [PluginOption], values: inout [String: PluginOptionValue]) {
    var affected = keys
    for _ in options {
      let children = options.filter { !affected.isDisjoint(with: $0.dependsOn ?? []) }.map(\.key)
      let prior = affected.count
      affected.formUnion(children)
      if prior == affected.count { break }
    }
    for option in options where affected.contains(option.key) { values[option.key] = option.defaultValue }
  }
}

public struct SiteCommonRule: Decodable, Sendable, Equatable {
  public let range, sort: Set<String>
  private enum Fields: String, CodingKey { case range, sort }

  public init(from decoder: Decoder) throws {
    let fields = try decoder.container(keyedBy: Fields.self)
    func supported(_ key: Fields, _ allowed: Set<String>) throws -> Set<String> {
      if let flag = try? fields.decode(Bool.self, forKey: key) { return flag ? allowed : [] }
      return allowed.intersection(try fields.decodeIfPresent([String].self, forKey: key) ?? [])
    }
    range = try supported(.range, ["min", "max"])
    sort = try supported(.sort, ["asc", "desc"])
  }

  public static let dimensions = ["pages", "likes", "duration", "score", "favorites"]

  public static func number(_ text: String) throws -> Decimal {
    let scanner = Scanner(string: text.trimmingCharacters(in: .whitespacesAndNewlines))
    scanner.locale = Locale(identifier: "en_US_POSIX")
    guard let n = scanner.scanDecimal(), scanner.isAtEnd, !n.isNaN else { throw SiteReadError.malformed }
    return n
  }

  public static func validated(_ draft: [String: [String: String]], rules: [String: SiteCommonRule]) throws -> [String: [String: PluginOptionValue]] {
    var result: [String: [String: PluginOptionValue]] = [:]
    var ordered = false
    for dimension in dimensions {
      guard let rule = rules[dimension], let fields = draft[dimension] else { continue }
      var record: [String: PluginOptionValue] = [:]
      for bound in rule.range {
        guard let input = fields[bound], !input.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { continue }
        let n = try number(input)
        guard dimension == "score" || n >= 0 else { throw SiteReadError.malformed }
        if dimension != "duration" {
          var original = n, integer = Decimal()
          NSDecimalRound(&integer, &original, 0, .down)
          guard integer == n, n >= -9_007_199_254_740_991, n <= 9_007_199_254_740_991 else { throw SiteReadError.malformed }
        }
        record[bound] = .number(n)
      }
      if case .number(let low) = record["min"], case .number(let high) = record["max"], low > high { throw SiteReadError.malformed }
      if let order = fields["order"], !order.isEmpty {
        guard !ordered, rule.sort.contains(order) else { throw SiteReadError.malformed }
        ordered = true
        record["order"] = .text(order)
      }
      if !record.isEmpty { result[dimension] = record }
    }
    return result
  }
}

public struct SiteFilterQuery: Hashable, Sendable {
  let source, scope, filter: String
  let feed, keyword: String?
  let parents: [String: PluginOptionValue]

  public init?(source: String, feed: String?, keyword: String, option: PluginOption, values: [String: PluginOptionValue], definitions: [PluginOption]) {
    guard option.dynamic == true else { return nil }
    var parents: [String: PluginOptionValue] = [:]
    for key in option.dependsOn ?? [] {
      guard let parent = definitions.first(where: { $0.key == key }), let value = values[key] else { return nil }
      let normalized: PluginOptionValue
      switch value {
      case .text(let text) where !text.isEmpty && parent.type == "number":
        guard let number = try? SiteCommonRule.number(text),
              parent.min.map({ number >= $0 }) ?? true, parent.max.map({ number <= $0 }) ?? true else { return nil }
        normalized = .number(number)
      case .text(let text) where !text.isEmpty: normalized = value
      case .number, .flag: normalized = value
      default: return nil
      }
      if parent.dynamic != true, let choices = parent.values, !choices.isEmpty,
         !choices.contains(where: { $0.value == normalized }) { return nil }
      parents[key] = normalized
    }
    self.source = source
    scope = feed == nil ? "search" : "feed"
    self.feed = feed
    self.keyword = feed == nil ? keyword : nil
    filter = option.key
    self.parents = parents
  }
}

extension ProgressSession {
  public func browseOptions(_ library: SourceLibrary, site: String, locale: String) async throws -> SiteBrowseOptions {
    let root = directory
    return try await run { _, request in
      let service = try library.service(directory: root, request: request)
      return try SiteBrowseOptions(manifest: service.sourceManifest(source: site, request: request), locale: locale)
    }
  }

  public func filterChoices(_ library: SourceLibrary, query: SiteFilterQuery, confirmation: ManualRead? = nil) async throws -> [PluginOption.Choice] {
    var request: [String: Any] = ["scope": query.scope, "filter": query.filter,
      "values": try JSONSerialization.jsonObject(with: JSONEncoder().encode(query.parents))]
    request["feed"] = query.feed
    request["keyword"] = query.keyword
    let data = try JSONSerialization.data(withJSONObject: [request])
    let raw = try await siteRead(library, site: query.source, method: .filterOptions,
                                 arguments: String(decoding: data, as: UTF8.self), confirmation: confirmation)
    return try JSONDecoder().decode([PluginOption.Choice].self, from: Data(raw.utf8))
  }
}
