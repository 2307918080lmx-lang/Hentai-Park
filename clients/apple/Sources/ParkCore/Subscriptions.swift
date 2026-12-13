import Foundation

public struct SubscriptionPostSummary:Identifiable,Sendable {
  public let id,title:String
  public let mediaKinds:Set<String>
  public let videoIDs:[String]
  public let hasText,onlyPreview,hasMedia:Bool
  fileprivate let origin:String
  fileprivate let raw:Data
  public func matches(_ mode:String)->Bool{
    switch mode {case "image","video":return mediaKinds.contains(mode);case "text":return !hasMedia && hasText;case "media":return hasMedia;default:return true}
  }
}
public struct SubscriptionPostBatch:Sendable {
  public let rows:[SubscriptionPostSummary]
  public let next:String?
}
public struct SubscriptionJoinedSource:Identifiable,Sendable {
  public let id,name:String
  public let communities:Bool
}
public struct SubscriptionJoinedRow:Identifiable,Decodable,Sendable{
  public let id:String
  public let label:String?
}
public struct SubscriptionJoinedPage:Sendable{
  public let rows:[SubscriptionJoinedRow]
  public let next:String?
}
extension ProgressSession{
  public func hasSubscriptionShorts(_ library:SourceLibrary,source:String)async throws->Bool{
    let base=directory
    return try await run{_,request in
      let manifest=try library.service(directory:base,request:request).sourceManifest(source:source,request:request)
      guard let fields=try JSONSerialization.jsonObject(with:Data(manifest.utf8)) as? [String:Any] else{throw SiteReadError.malformed}
      return fields["postShortVideos"] as? Bool==true
    }
  }
  public func joinedSources(_ library:SourceLibrary)async throws->[SubscriptionJoinedSource]{
    let base=directory
    return try await run{_,request in
      let svc=try library.service(directory:base,request:request)
      guard let entries=try JSONSerialization.jsonObject(with:Data(svc.discoverySources(request:request).utf8)) as? [[String:Any]] else{throw SiteReadError.malformed}
      var out=[SubscriptionJoinedSource]()
      for entry in entries where entry["subscription"] as? Bool==true && entry["enabled"] as? Bool != false {
        guard let k=entry["key"] as? String else{continue}
        let raw=try svc.sourceManifest(source:k,request:request)
        guard let manifest=try JSONSerialization.jsonObject(with:Data(raw.utf8)) as? [String:Any],let spec=manifest["subscription"] as? [String:Any],spec["joinedTargets"] as? Bool==true else{continue}
        out.append(.init(id:k,name:entry["name"] as? String ?? k,communities:spec["communities"] as? Bool==true))
      }
      return out
    }
  }
  public func joinedTargets(_ library:SourceLibrary,site:SubscriptionJoinedSource,communities:Bool,query:String,cursor:String?,confirmation:ManualRead?)async throws->SubscriptionJoinedPage{
    guard !communities || site.communities else{throw SiteReadError.malformed}
    var options=["mode":"page"]
    if communities{options["kind"]="community"}
    if !query.isEmpty{options["query"]=query}
    if let cursor{options["cursor"]=cursor}
    let raw=try await siteRead(library,site:site.id,method:.subscriptionTargets,arguments:String(decoding:try JSONEncoder().encode([options]),as:UTF8.self),confirmation:confirmation)
    struct Output:Decodable{let targets:[SubscriptionJoinedRow];let cursor:String?;let hasNext:Bool?}
    let value=try JSONDecoder().decode(Output.self,from:Data(raw.utf8))
    guard value.targets.count<=2000 else{throw SiteReadError.malformed}
    let token=value.cursor.flatMap{$0.isEmpty ? nil:$0}
    guard value.hasNext != true || token != nil,token==nil || (token != cursor) else{throw SiteReadError.malformed}
    var seen=Set<String>()
    return .init(rows:value.targets.filter{!$0.id.isEmpty && seen.insert($0.id).inserted},next:value.hasNext==false ? nil:token)
  }
  public func subscriptionSearch(_ library:SourceLibrary,site:InstalledSite,dimension:String,target:String,confirmation:ManualRead?)async throws->DetailSearchTag{
    struct Answer:Decodable{let keyword:String;let filters:[String:PluginOptionValue]}
    let arg=String(decoding:try JSONEncoder().encode([["dimension":dimension,"target":target]]),as:UTF8.self)
    let raw=try await siteRead(library,site:site.key,method:.subscriptionQuery,arguments:arg,confirmation:confirmation)
    let reply=try JSONDecoder().decode(Answer.self,from:Data(raw.utf8))
    guard !reply.keyword.isEmpty || !reply.filters.isEmpty else{throw SiteReadError.malformed}
    return DetailSearchTag(name:reply.keyword,keyword:reply.keyword,filters:reply.filters)
  }
  public func subscriptionPosts(_ library:SourceLibrary,site:InstalledSite,target:String,cursor:String?,reveal:Bool,confirmation:ManualRead?)async throws->SubscriptionPostBatch{
    let args:[Any]=[target,["cursor":cursor as Any? ?? NSNull()]]
    let raw=try await siteRead(library,site:site.key,method:.subscriptionPosts,arguments:String(decoding:try JSONSerialization.data(withJSONObject:args),as:UTF8.self),confirmation:confirmation)
    guard let batch=try JSONSerialization.jsonObject(with:Data(raw.utf8)) as? [String:Any],let items=batch["items"] as? [[String:Any]],items.count<=2000,let more=batch["hasNext"] as? Bool else{throw SiteReadError.malformed}
    let next=batch["cursor"] as? String
    guard !more || (next?.isEmpty==false && next != cursor) else{throw SiteReadError.malformed}
    var canonical=[[String:Any]]()
    for var item in items{
      guard let id=item["id"] as? String,!id.isEmpty else{throw SiteReadError.malformed}
      if (item["title"] as? String)?.isEmpty != false{item["title"]=(item["text"] as? String)?.split(separator:"\n").first.map{String($0.prefix(120))} ?? id}
      canonical.append(item)
    }
    let doc=try JSONSerialization.data(withJSONObject:["items":canonical,"hasNext":false] as [String:Any])
    let display=try await decodeSitePage(String(decoding:doc,as:UTF8.self),source:site.key,cursor:nil,revealBlocked:reveal)
    var rawByID=[String:[String:Any]]()
    for item in canonical{if let id=item["id"] as? String,rawByID[id]==nil{rawByID[id]=item}}
    var seen=Set<String>()
    let rows=try display.items.filter{seen.insert($0.id).inserted}.map{work in
      guard let obj=rawByID[work.id] else{throw SiteReadError.malformed}
      let media=obj["media"] as? [[String:Any]] ?? []
      var videos=Set<String>()
      let ids=media.compactMap{m->String? in guard m["type"] as? String=="video",let id=m["id"] as? String,!id.isEmpty,videos.insert(id).inserted else{return nil};return id}
      return SubscriptionPostSummary(id:work.id,title:work.title,mediaKinds:Set(media.compactMap{$0["type"] as? String}),videoIDs:ids,hasText:!(obj["text"] as? String ?? "").trimmingCharacters(in:.whitespacesAndNewlines).isEmpty,onlyPreview:work.onlyPreviews,hasMedia:!media.isEmpty,origin:site.key,raw:try JSONSerialization.data(withJSONObject:obj))
    }
    return SubscriptionPostBatch(rows:rows,next:more ? next:nil)
  }
  public func openSubscriptionPost(_ row:SubscriptionPostSummary,site:String)async throws->SiteWork{
    guard row.origin==site,let obj=try JSONSerialization.jsonObject(with:row.raw) as? [String:Any],obj["id"] as? String == row.id else{throw SiteReadError.malformed}
    return try await decodeSubscriptionPost(obj,source:site)
  }
}

public struct SubscriptionUpdates: Decodable, Sendable {
  public struct Target: Decodable, Identifiable, Sendable {
    public let id: String
    public let label: String
    public let error: String
    public let source: String
    public let target: String
    public let dimension: String
    public let notify: Bool
    public let enabled: Bool
  }
  public struct Event: Decodable, Identifiable, Sendable {
    public struct Route: Decodable, Sendable {
      public let id: String
      public let workId: String
      public let chapterId: String
      public let kind: String
    }
    public let key: String
    public let title: String
    public let source: String
    public let unread: Bool
    public let createdAt: Int64
    public let route: Route
    public var id: String { key }
  }
  public let targets: [Target]
  public let events: [Event]
}

extension ProgressSession {
  public func subscriptionPostTarget(event: String, source: String) async throws -> String {
    guard let target = try await run({ store, _ in try store.subscriptionPostTarget(key: event, source: source) })
    else { throw SiteReadError.malformed }
    return target
  }

  public func setSubscriptionNotifications(_ enabled: Bool, preview: Bool) async throws {
    let name = preview ? "subscriptionNotificationPreview" : "subscriptionNotifications"
    try await run { store, _ in try store.savePreference(name: name, json: enabled ? "true" : "false") }
  }

  /// 系统授权由宿主核对。提交回执按领取批次写回，旧回调不能完成后来一次领取。
  public func deliverSubscriptionNotifications(
    systemLanguage: String,
    post: @escaping @Sendable (_ id: Int32, _ title: String, _ body: String, _ includesPreview: Bool) async throws -> Void
  ) async throws {
    struct Claim: Decodable { let key: String; let claim: Int64; let id: Int32; let title: String }
    for _ in 0..<500 {
      guard try await privacySettings().permitsSubscriptionNotification else { return }
      let claimed = try await run { store, _ in try store.claimSubscriptionNotification() }
      guard let claimed else { return }
      let event = try JSONDecoder().decode(Claim.self, from: Data(claimed.utf8))
      var delivered = false
      var failure: Error?
      do {
        let settings = try await privacySettings()
        if settings.permitsSubscriptionNotification {
          let language = settings.language.flatMap { $0.isEmpty || $0 == "system" ? nil : $0 }
          let copy = try CopyCatalog(locale: language ?? systemLanguage, pluginJson: nil)
          let preview = settings.permitsNotificationPresentation(includesPreview: true)
          let title = copy.text(key: "订阅内容有更新", params: [:])
          let body = preview ? event.title : copy.text(key: "打开应用查看更新", params: [:])
          try Task.checkCancellation()
          try await post(event.id, title, body, preview)
          delivered = true
        }
      } catch { failure = error }
      let accepted = delivered
      // 系统可能已接收通知；父任务到期时仍要完成这一次数据库回执。
      try await Task {
        try await self.run { store, _ in
          try store.finishSubscriptionNotification(key: event.key, claim: event.claim, delivered: accepted)
        }
      }.value
      if let failure { throw failure }
      if !accepted { return }
    }
  }

  public func setSubscriptionHours(_ hours: Int) async throws {
    guard [0, 1, 3, 6, 12, 24].contains(hours) else { throw SiteReadError.malformed }
    try await run { store, _ in try store.savePreference(name: "subscriptionUpdateHours", json: String(hours)) }
  }

  public func subscriptionSites(_ library: SourceLibrary, locale: String) async throws -> [SubscriptionSite] {
    let root = directory
    return try await run { _, request in
      try library.service(directory: root, request: request).subscriptionSites(locale: locale, request: request)
    }
  }

  public func saveSubscription(_ library: SourceLibrary, original: String?, source: String, dimension: String,
                               input: String, label: String) async throws -> Bool {
    let root = directory
    return try await run { store, request in
      try library.service(directory: root, request: request).saveSubscription(
        store: store, original: original, source: source, dimension: dimension, input: input, label: label, request: request)
    }
  }

  public func setSubscriptionOption(_ id: String, check: Bool? = nil, notify: Bool? = nil) async throws {
    try await run { store, _ in try store.setSubscriptionOption(id: id, check: check, notify: notify) }
  }

  public func removeSubscription(_ id: String) async throws {
    try await run { store, _ in try store.removeSubscription(id: id) }
  }

  public func subscriptionUpdates(after: SubscriptionUpdates.Event? = nil) async throws -> SubscriptionUpdates {
    try await run { store, _ in
      let targets = try JSONDecoder().decode([SubscriptionUpdates.Target].self, from: Data(store.subscriptionTargets().utf8))
      let events = try JSONDecoder().decode([SubscriptionUpdates.Event].self, from: Data(
        store.subscriptionEventPage(afterTime: after?.createdAt, afterKey: after?.key ?? "", limit: 101).utf8))
      return SubscriptionUpdates(targets: targets, events: events)
    }
  }

  public func readAllSubscriptionEvents() async throws {
    try await run { store, _ in try store.readAllSubscriptionEvents() }
  }

  public func removeSubscriptionEvents(_ key: String?) async throws {
    try await run { store, _ in try store.removeSubscriptionEvents(key: key) }
  }

  public func readSubscriptionEvent(_ id: String) async throws {
    try await run { store, _ in try store.readSubscriptionEvent(key: id) }
  }

  public func checkSubscriptions(_ library: SourceLibrary, force: Bool) async throws -> Bool {
    let settings = try await privacySettings()
    // 后台调度共用此入口。跳过不消耗检查周期，手动检查仍可使用。
    guard settings.adultConfirmed == true, force || (settings.incognito != true && settings.subscriptionHours > 0) else { return true }
    let root = directory
    return try await run { store, request in
      struct Result: Decodable { let failed: Int }
      let result = try library.service(directory: root, request: request)
        .checkSubscriptions(store: store, force: force, request: request)
      return try JSONDecoder().decode(Result.self, from: Data(result.utf8)).failed == 0
    }
  }
}
