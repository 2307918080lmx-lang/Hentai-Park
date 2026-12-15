import Foundation
import Network
import WebKit
#if canImport(UIKit)
import UIKit
#endif

public enum SiteWindowCookies {
  public static func headers(_ cookies: [HTTPCookie], host: String, url: URL) -> [String] {
    var rows = [String]()
    let formatter = DateFormatter()
    formatter.locale = Locale(identifier: "en_US_POSIX")
    formatter.timeZone = TimeZone(secondsFromGMT: 0)
    formatter.dateFormat = "EEE, dd MMM yyyy HH:mm:ss 'GMT'"
    for cookie in cookies {
      let domain = cookie.domain.lowercased()
      let domainMatches = domain == host ||
        (domain.hasPrefix(".") && (host == String(domain.dropFirst()) || host.hasSuffix(domain)))
      guard domainMatches else { continue }
      let path = url.path.isEmpty ? "/" : url.path
      guard path == cookie.path || path.hasPrefix(cookie.path.hasSuffix("/") ? cookie.path : cookie.path + "/") else { continue }
      var fields = ["\(cookie.name)=\(cookie.value)", "Path=" + cookie.path]
      if domain.hasPrefix(".") { fields.append("Domain=" + domain) }
      if cookie.isSecure { fields.append("Secure") }
      if cookie.isHTTPOnly { fields.append("HttpOnly") }
      if let expires = cookie.expiresDate { fields.append("Expires=" + formatter.string(from: expires)) }
      if let sameSite = cookie.properties?[HTTPCookiePropertyKey(rawValue: "SameSite")] as? String {
        fields.append("SameSite=" + sameSite)
      }
      rows.append(fields.joined(separator: "; "))
    }
    return rows
  }
}

/// UniFFI invokes the synchronous callback on a worker thread. WebKit stays on the main actor.
final class AppleSourceBrowser: SourceBrowser, @unchecked Sendable {
  private final class Reply: @unchecked Sendable {
    let ready = DispatchSemaphore(value: 0)
    var value = #"{"error":"NETWORK"}"#
    func send(_ response: String) {
      value = response
      ready.signal()
    }
  }

  private struct Session: Hashable {
    let source: String
    let id: String
  }

  @MainActor private var pages: [String: BrowserPage] = [:]
  @MainActor private var idle: [Session: (page: BrowserPage, request: String)] = [:]
  @MainActor private var mediaPages: [Session: BrowserPage] = [:]
  @MainActor private var cancelled: Set<String> = []
  @MainActor private var closed: Set<Session> = []
  private let slots = DispatchSemaphore(value: 3)
  private let admission = NSCondition()
  private var busy = Set<Session>()
  private var interrupted = Set<String>()
  private var background = false
  private var epoch = 0
  private var observers = [NSObjectProtocol]()

  private func setBackground(_ value: Bool) {
    admission.lock()
    if background != value { epoch += 1 }
    background = value
    admission.broadcast()
    admission.unlock()
  }

  private func observeLifecycle() {
    #if canImport(UIKit)
    let center = NotificationCenter.default
    observers = [
      center.addObserver(forName: UIApplication.didEnterBackgroundNotification,
                         object: nil, queue: .main) { [weak self] _ in self?.setBackground(true) },
      center.addObserver(forName: UIApplication.willEnterForegroundNotification,
                         object: nil, queue: .main) { [weak self] _ in self?.setBackground(false) }
    ]
    #endif
  }

  deinit {
    for observer in observers { NotificationCenter.default.removeObserver(observer) }
  }

  private func isInterrupted(_ id: String) -> Bool {
    admission.lock()
    defer { admission.unlock() }
    return interrupted.contains(id)
  }

  // Waiting readers for an existing origin must not occupy all browser slots.
  private func reserve(_ key: Session, id: String, until deadline: DispatchTime) -> Bool {
    admission.lock()
    defer { admission.unlock() }
    while busy.contains(key) {
      if interrupted.contains(id) || DispatchTime.now() >= deadline { return false }
      _ = admission.wait(until: Date(timeIntervalSinceNow: 0.1))
    }
    busy.insert(key)
    return true
  }

  private func release(_ key: Session) {
    admission.lock()
    busy.remove(key)
    admission.broadcast()
    admission.unlock()
  }
  private let proxy: URL?

  init?(proxy address: String) {
    let raw = address.trimmingCharacters(in: .whitespacesAndNewlines)
    if raw.isEmpty { proxy = nil; observeLifecycle(); return }
    guard #available(iOS 17.0, macOS 14.0, *),
          let url = URL(string: raw.contains("://") ? raw : "http://" + raw),
          let scheme = url.scheme?.lowercased(), ["http", "https"].contains(scheme),
          url.host != nil, url.user == nil, url.password == nil,
          (1...65535).contains(url.port ?? 80) else { return nil }
    proxy = url
    observeLifecycle()
  }

  func request(source: String, payload: String) -> String {
    guard let input = try? JSONSerialization.jsonObject(with: Data(payload.utf8)) as? [String: Any]
    else { return #"{"error":"CONFIG"}"# }
    if let id = input["cancelRequest"] as? String {
      admission.lock()
      interrupted.insert(id)
      admission.broadcast()
      admission.unlock()
      DispatchQueue.main.async { self.cancel(id) }
      DispatchQueue.global().asyncAfter(deadline: .now() + 60) { [weak self] in
        guard let self else { return }
        self.admission.lock()
        self.interrupted.remove(id)
        self.admission.unlock()
      }
      return "{}"
    }
    if let id = input["closeSession"] as? String {
      DispatchQueue.main.async { self.close(Session(source: source, id: id)) }
      return "{}"
    }
    guard !Thread.isMainThread, let id = input["requestId"] as? String,
          let origin = input["origin"] as? String, let url = URL(string: origin),
          let domains = (input["documentDomains"] ?? input["domains"]) as? [String]
    else { return #"{"error":"CONFIG"}"# }
    guard url.scheme == "https", url.port == nil || url.port == 443,
          url.user == nil, url.password == nil, url.query == nil, url.fragment == nil,
          url.path.isEmpty || url.path == "/", let host = url.host?.lowercased(),
          domains.contains(where: { domain in
            let name = domain.lowercased()
            return !name.isEmpty && (host == name || host.hasSuffix("." + name))
          }) else { return #"{"error":"BLOCKED"}"# }
    let start = DispatchTime.now()
    let hasAutoConfirmation = (input["confirmation"] as? [String: Any])?["auto"] is [String: Any]
    let deadline = start + (hasAutoConfirmation ? 45 : 35)
    let cancelledResult = #"{"error":"CANCELLED"}"#
    admission.lock()
    let originalEpoch = epoch
    let startedHidden = background
    admission.unlock()
    func run(until end: DispatchTime) -> String {
      if isInterrupted(id) { return cancelledResult }
      return perform(source: source, id: id, input: input, payload: payload, origin: origin,
                     url: url, domains: domains, deadline: end)
    }
    let raw = run(until: deadline)
    guard input["foregroundRecovery"] as? Bool == true, input["mediaSession"] == nil,
          let failure = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
          let code = failure["error"] as? String,
          ["CONNECTION", "NETWORK", "RECEIVE_TIMEOUT"].contains(code) else { return raw }
    let limit = start + (hasAutoConfirmation ? 55 : 45)
    admission.lock()
    let crossedBackground = startedHidden || originalEpoch != epoch
    while background && !interrupted.contains(id) && DispatchTime.now() < limit {
      _ = admission.wait(until: Date(timeIntervalSinceNow: 0.1))
    }
    admission.unlock()
    guard crossedBackground, DispatchTime.now() < limit else { return raw }
    return run(until: limit)
  }

  private func perform(source: String, id: String, input: [String: Any], payload: String,
                       origin: String, url: URL, domains: [String], deadline: DispatchTime) -> String {
    let reply = Reply()
    let session = (input["mediaSession"] as? String).map { Session(source: source, id: $0) }
    let reusable = session == nil && input["documentDomains"] == nil &&
      input["allowDocument"] as? Bool != false && input["redirect"] as? String != "error"
    let key = Session(source: source, id: origin)
    if reusable && !reserve(key, id: id, until: deadline) {
      return isInterrupted(id) ? #"{"error":"CANCELLED"}"# : #"{"error":"TIMEOUT"}"#
    }
    defer { if reusable { release(key) } }
    while slots.wait(timeout: min(deadline, .now() + 0.1)) != .success {
      if isInterrupted(id) { return #"{"error":"CANCELLED"}"# }
      if DispatchTime.now() >= deadline { return #"{"error":"TIMEOUT"}"# }
    }
    defer { slots.signal() }
    DispatchQueue.main.async {
      if self.cancelled.remove(id) != nil || session.map({ self.closed.contains($0) }) == true {
        reply.send(#"{"error":"CANCELLED"}"#)
        return
      }
      let page: BrowserPage
      if let session, let existing = self.mediaPages[session], !existing.closed {
        guard existing.origin == url && existing.domains == domains else {
          reply.send(#"{"error":"BLOCKED"}"#)
          return
        }
        page = existing
      } else {
        let previous = reusable ? self.idle.removeValue(forKey: key)?.page : nil
        if let previous, previous.canReuse(input, domains: domains) {
          page = previous
        } else {
          previous?.close(#"{"error":"CANCELLED"}"#)
          page = BrowserPage(origin: url, domains: domains, media: session != nil, proxy: self.proxy)
        }
        if let session { self.mediaPages[session] = page }
        page.start(input: input, deadline: deadline)
      }
      self.pages[id] = page
      page.enqueue(id: id, payload: payload) { [weak self, weak page] value in
        if let self, let page, reusable, page.reusable, self.idle.count < 3,
           self.idle[key] == nil {
          self.idle[key] = (page, id)
          DispatchQueue.main.asyncAfter(deadline: .now() + 30) { [weak self] in
            guard let self, self.idle[key]?.request == id else { return }
            self.idle.removeValue(forKey: key)?.page.close(#"{"error":"CANCELLED"}"#)
          }
        }
        self?.pages.removeValue(forKey: id)
        if let session, let page, page.closed, self?.mediaPages[session] === page {
          self?.mediaPages.removeValue(forKey: session)
        }
        reply.send(value)
      }
    }
    guard reply.ready.wait(timeout: deadline) == .success else {
      DispatchQueue.main.async { self.cancel(id) }
      return #"{"error":"TIMEOUT"}"#
    }
    return reply.value
  }

  @MainActor private func cancel(_ id: String) {
    if let page = pages[id] { page.cancel(id); return }
    cancelled.insert(id)
    DispatchQueue.main.asyncAfter(deadline: .now() + 60) { self.cancelled.remove(id) }
  }

  @MainActor private func close(_ session: Session) {
    closed.insert(session)
    mediaPages.removeValue(forKey: session)?.close(#"{"error":"CANCELLED"}"#)
    DispatchQueue.main.asyncAfter(deadline: .now() + 60) { self.closed.remove(session) }
  }
}

@MainActor private final class BrowserPage: NSObject, WKNavigationDelegate {
  struct Job {
    let id: String
    let payload: String
    let completion: (String) -> Void
  }
  let origin: URL
  let domains: [String]
  private let media: Bool
  private let view: WKWebView
  private var queue: [Job] = []
  private var current: Job?
  private var ready = false
  private(set) var closed = false
  private var status = 200
  private var syncSession = false
  private var documentURL: URL?
  private var recovering = false
  private var challengeRetried = false
  private var submittedGeneration: Int?
  private var submissions = 0
  private var confirmationDeadline = DispatchTime.now()
  private var confirmationFailure = ""
  private var generation = 0
  private var activeNavigation: WKNavigation?
  private var documentDeadline = DispatchTime.now()
  private var requestDeadline = DispatchTime.now()
  private var seed: [[String: String]] = []
  private(set) var reusable = false
  private var bootstrapURL: URL { origin.appendingPathComponent("robots.txt") }

  func canReuse(_ input: [String: Any], domains: [String]) -> Bool {
    reusable && !closed && !view.isLoading && domains == self.domains &&
      input["resetContext"] as? Bool != true && view.customUserAgent == input["userAgent"] as? String &&
      seed == (input["cookies"] as? [[String: String]] ?? [])
  }

  init(origin: URL, domains: [String], media: Bool, proxy: URL?) {
    let configuration = WKWebViewConfiguration()
    configuration.websiteDataStore = .nonPersistent()
    if #available(iOS 17.0, macOS 14.0, *), let proxy, let host = proxy.host {
      let secure = proxy.scheme?.lowercased() == "https"
      let port = NWEndpoint.Port(rawValue: UInt16(proxy.port ?? (secure ? 443 : 80)))!
      let endpoint = NWEndpoint.hostPort(host: NWEndpoint.Host(host), port: port)
      configuration.websiteDataStore.proxyConfigurations = [
        ProxyConfiguration(httpCONNECTProxy: endpoint, tlsOptions: secure ? NWProtocolTLS.Options() : nil)
      ]
    }
    view = WKWebView(frame: .zero, configuration: configuration)
    self.origin = origin
    self.domains = domains
    self.media = media
    super.init()
    view.navigationDelegate = self
  }

  func start(input: [String: Any], deadline: DispatchTime) {
    requestDeadline = deadline
    ready = false
    reusable = false
    recovering = false
    challengeRetried = false
    submittedGeneration = nil
    submissions = 0
    documentURL = nil
    status = 200
    syncSession = !media && input["documentDomains"] == nil &&
      input["credentials"] as? String != "omit" && input["allowDocument"] as? Bool != false
    view.customUserAgent = input["userAgent"] as? String
    if media {
      view.load(URLRequest(url: bootstrapURL, timeoutInterval: 15))
      return
    }
    let headers = input["headers"] as? [String: String] ?? [:]
    if syncSession, input["method"] as? String == "GET",
       input["redirect"] as? String != "error", input["responseType"] as? String != "base64",
       input["body"] == nil || input["body"] is NSNull,
       headers.isEmpty || (headers.count == 1 && headers["accept"]?.lowercased().contains("text/html") == true),
       let address = input["url"] as? String, let url = URL(string: address),
       url.scheme == "https", url.host == origin.host, url.user == nil, url.password == nil,
       (url.port ?? 443) == (origin.port ?? 443) {
      documentURL = url
    }
    let rows = input["cookies"] as? [[String: String]] ?? []
    seed = rows
    Task { @MainActor in
      for row in rows {
        guard !closed, let address = row["url"], let url = URL(string: address),
              url.scheme == "https", let header = row["header"] else { continue }
        for cookie in HTTPCookie.cookies(withResponseHeaderFields: ["Set-Cookie": header], for: url) {
          await view.configuration.websiteDataStore.httpCookieStore.setCookie(cookie)
        }
      }
      guard !closed else { return }
      if let url = documentURL {
        var request = URLRequest(url: url)
        request.setValue(headers["accept"], forHTTPHeaderField: "Accept")
        view.load(request)
      } else {
        view.loadHTMLString("<!doctype html><body></body>", baseURL: origin)
      }
    }
  }

  func enqueue(id: String, payload: String, completion: @escaping (String) -> Void) {
    guard !closed else { completion(#"{"error":"CANCELLED"}"#); return }
    queue.append(Job(id: id, payload: payload, completion: completion))
    runNext()
  }

  func cancel(_ id: String) {
    if let index = queue.firstIndex(where: { $0.id == id }) {
      let job = queue.remove(at: index)
      if queue.isEmpty && current == nil && !ready { close(#"{"error":"CANCELLED"}"#) }
      job.completion(#"{"error":"CANCELLED"}"#)
    } else if current?.id == id {
      view.evaluateJavaScript("globalThis.controller?.abort()", in: nil, in: .defaultClient) { _ in }
      complete(id, #"{"error":"CANCELLED"}"#)
    }
  }

  func close(_ response: String) {
    guard !closed else { return }
    closed = true
    view.navigationDelegate = nil
    view.stopLoading()
    let pending = queue
    queue.removeAll()
    let job = current
    current = nil
    job?.completion(response)
    for queued in pending { queued.completion(response) }
  }

  private func complete(_ id: String, _ response: String) {
    guard let job = current, job.id == id else { return }
    current = nil
    job.completion(response)
    runNext()
  }

  private func runNext() {
    guard ready, !closed, current == nil, !queue.isEmpty else { return }
    let job = queue.removeFirst()
    current = job
    view.callAsyncJavaScript(Self.script, arguments: ["payload": job.payload],
                             in: nil, in: .defaultClient) { [weak self] result in
      guard let self, self.current?.id == job.id else { return }
      let raw = (try? result.get() as? String) ?? #"{"error":"NETWORK"}"#
      if self.syncSession {
        self.finishRead(job.id, raw)
      } else {
        self.complete(job.id, raw)
      }
    }
  }

  private func finishRead(_ id: String, _ raw: String) {
    guard var value = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
          let status = value["status"] as? Int,
          let address = value["url"] as? String, let url = URL(string: address),
          url.scheme == "https", url.user == nil, url.password == nil,
          let host = url.host?.lowercased(), host == origin.host?.lowercased(),
          (url.port ?? 443) == (origin.port ?? 443) else { complete(id, raw); return }
    if value["_needsChallenge"] as? Bool == true {
      let embedded = value["_embeddedTurnstile"] as? Bool == true
      let cap: Double = embedded ? 10 : 22
      let targetDeadline = min(requestDeadline - 2, .now() + cap)
      if syncSession, !recovering, !challengeRetried, let job = current,
         let input = try? JSONSerialization.jsonObject(with: Data(job.payload.utf8)) as? [String: Any],
         input["method"] as? String == "GET", input["body"] == nil || input["body"] is NSNull,
         input["allowChallenge"] as? Bool != false, input["redirect"] as? String != "error",
         let requested = input["url"] as? String, let target = URL(string: requested),
         target.scheme == "https", target.host?.lowercased() == host, (target.port ?? 443) == 443,
         target.user == nil, target.password == nil,
         targetDeadline > .now() + 3 {
        challengeRetried = true
        reusable = false
        ready = false
        current = nil
        queue.insert(job, at: 0)
        documentURL = target
        documentDeadline = targetDeadline
        view.load(URLRequest(url: target, timeoutInterval: 15))
        return
      }
      let fallback: [String: Any] = ["status": status, "url": address, "headers": [:],
                                     "bodyBase64": "", "confirmationRequired": true]
      let encoded = try? JSONSerialization.data(withJSONObject: fallback)
      complete(id, encoded.map { String(decoding: $0, as: UTF8.self) } ?? raw)
      return
    }
    guard (200..<300).contains(status) else { complete(id, raw); return }
    if value["confirmationRequired"] as? Bool == true {
      guard !recovering, let job = current,
            let input = try? JSONSerialization.jsonObject(with: Data(job.payload.utf8)) as? [String: Any],
            input["method"] as? String == "GET", input["body"] == nil || input["body"] is NSNull,
            input["allowConfirmation"] as? Bool != false, input["redirect"] as? String != "error",
            let rule = input["confirmation"] as? [String: Any], let auto = rule["auto"] as? [String: Any],
            let requested = input["url"] as? String, let target = URL(string: requested),
            target.scheme == "https", target.host?.lowercased() == host, (target.port ?? 443) == 443,
            target.user == nil, target.password == nil else { complete(id, raw); return }
      let isMultiStage = auto["questionnaire"] is [String: Any]
      let targetDeadline = min(requestDeadline - 2, .now() + (isMultiStage ? 24 : 18))
      guard targetDeadline > .now() + 4 else { complete(id, raw); return }
      // Keep the original read queued across the form's navigation. Its single replay
      // uses the original request headers and address, never the form's submission URL.
      recovering = true
      reusable = false
      submittedGeneration = nil
      submissions = 0
      confirmationDeadline = targetDeadline
      confirmationFailure = raw
      ready = false
      current = nil
      queue.insert(job, at: 0)
      documentURL = url
      DispatchQueue.main.asyncAfter(deadline: confirmationDeadline) { [weak self] in
        guard let self, self.recovering, !self.closed, self.queue.first?.id == id else { return }
        self.close(self.confirmationFailure)
      }
      if view.url == url && !view.isLoading { inspectConfirmation(job, stable: nil) }
      else { view.load(URLRequest(url: url, timeoutInterval: 15)) }
      return
    }
    if recovering || challengeRetried { value["recoveryAttempted"] = true }
    Task { @MainActor in
      let jar = view.configuration.websiteDataStore.httpCookieStore
      let cookies: [HTTPCookie] = await withCheckedContinuation { done in
        jar.getAllCookies { done.resume(returning: $0) }
      }
      guard !closed, current?.id == id else { return }
      let agent = try? await view.evaluateJavaScript("navigator.userAgent", in: nil, in: .defaultClient)
      guard !closed, current?.id == id else { return }
      let headers = SiteWindowCookies.headers(cookies, host: host, url: url)
      if value.removeValue(forKey: "_hiddenGate") as? Bool == true || recovering,
         let payload = current?.payload,
         let input = try? JSONSerialization.jsonObject(with: Data(payload.utf8)) as? [String: Any],
         let rule = input["confirmation"] as? [String: Any],
         let required = rule["requiredCookies"] as? [String] {
        let names = Set(headers.compactMap { header -> String? in
          let pair = header.prefix { $0 != ";" }.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
          guard pair.count == 2, !pair[1].isEmpty else { return nil }
          return String(pair[0])
        })
        if !required.allSatisfy(names.contains) {
          value["confirmationRequired"] = true
          value["bodyBase64"] = ""
          let encoded = try? JSONSerialization.data(withJSONObject: value)
          complete(id, encoded.map { String(decoding: $0, as: UTF8.self) } ?? #"{"error":"CONFIG"}"#)
          return
        }
      }
      value["cookies"] = headers
      value["userAgent"] = agent as? String
      reusable = !recovering
      let encoded = try? JSONSerialization.data(withJSONObject: value)
      complete(id, encoded.map { String(decoding: $0, as: UTF8.self) } ?? raw)
    }
  }

  private func inspectConfirmation(_ job: Job, stable: (marker: String, since: DispatchTime)?) {
    guard !closed, queue.first?.id == job.id, recovering else { return }
    guard DispatchTime.now() < confirmationDeadline, let target = documentURL,
          let url = view.url, allowed(url), (200..<300).contains(status) else {
      close(confirmationFailure)
      return
    }
    let version = generation
    let alreadySubmitted = submittedGeneration == version || submissions >= 4
    let script = "return " + documentConfirmationScript() +
      "(JSON.parse(payload).confirmation, target, submitted)"
    view.callAsyncJavaScript(script, arguments: ["payload": job.payload, "target": target.absoluteString,
                                                 "submitted": alreadySubmitted], in: nil, in: .defaultClient) { [weak self] result in
      guard let self, !self.closed, self.recovering, self.queue.first?.id == job.id else { return }
      guard DispatchTime.now() < self.confirmationDeadline else {
        self.close(self.confirmationFailure)
        return
      }
      let state = try? result.get() as? String
      if state == "SUBMITTED" {
        self.submittedGeneration = version
        self.submissions += 1
      } else if state == nil || version != self.generation || self.view.url != url {
        self.submittedGeneration = version
      }
      guard version == self.generation else { return }
      var next: (marker: String, since: DispatchTime)?
      if let state, state.hasPrefix("READY:"), self.view.url == url {
        if let stable, stable.marker == state {
          if DispatchTime.now() >= stable.since + 0.5 {
            self.ready = true
            self.runNext()
            return
          }
          next = stable
        } else { next = (state, .now()) }
      }
      let observation = next
      DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) { [weak self] in
        guard let self, self.generation == version else { return }
        self.inspectConfirmation(job, stable: observation)
      }
    }
  }

  private func allowed(_ url: URL?) -> Bool {
    guard let url else { return false }
    if !media && documentURL == nil { return url == origin || url.absoluteString == "about:blank" }
    guard url.scheme == "https", url.port == nil || url.port == 443,
          url.user == nil, url.password == nil, let host = url.host?.lowercased() else { return false }
    if !media { return host == origin.host?.lowercased() }
    return domains.contains { domain in
      let name = domain.lowercased()
      return !name.isEmpty && (host == name || host.hasSuffix("." + name))
    }
  }

  func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
               decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
    if action.targetFrame?.isMainFrame != true {
      let raw = action.request.url?.absoluteString ?? ""
      let host = action.request.url?.host?.lowercased()
      let isCf = action.request.url?.scheme?.lowercased() == "https" && host == "challenges.cloudflare.com" &&
        action.request.url?.user == nil && action.request.url?.password == nil &&
        (action.request.url?.port == nil || action.request.url?.port == 443)
      if raw == "about:blank" || raw == "about:srcdoc" || isCf {
        decisionHandler(.allow)
      } else {
        decisionHandler(.cancel)
      }
      return
    }
    guard !closed, allowed(action.request.url) else {
      decisionHandler(.cancel)
      close(#"{"error":"BLOCKED"}"#)
      return
    }
    decisionHandler(.allow)
  }

  func webView(_ webView: WKWebView, decidePolicyFor response: WKNavigationResponse,
               decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void) {
    guard !closed, response.isForMainFrame, allowed(response.response.url) else {
      decisionHandler(.cancel)
      close(#"{"error":"BLOCKED"}"#)
      return
    }
    status = (response.response as? HTTPURLResponse)?.statusCode ?? 200
    decisionHandler(.allow)
  }

  func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
    activeNavigation = navigation
    generation += 1
    ready = false
    status = 200
    if let job = current { complete(job.id, #"{"error":"CONNECTION"}"#) }
  }

  func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
    guard !closed, navigation === activeNavigation else { return }
    guard allowed(webView.url) else { close(#"{"error":"BLOCKED"}"#); return }
    if recovering, let job = queue.first {
      inspectConfirmation(job, stable: nil)
      return
    }
    if !challengeRetried {
      documentDeadline = min(requestDeadline - 2, .now() + 25)
    }
    if documentURL != nil, let job = queue.first {
      inspectDocument(job, stable: false)
      return
    }
    guard media else { ready = true; runNext(); return }
    inspectMediaDocument(until: documentDeadline)
  }

  private func inspectDocument(_ job: Job, stable: Bool, turnstileSince: DispatchTime? = nil) {
    guard !closed, queue.first?.id == job.id else { return }
    let version = generation
    let script = #"""
      if (document.contentType !== 'text/html') return null;
      if (document.readyState && document.readyState !== 'complete') return 'LOADING';
      const html = document.documentElement?.outerHTML || '';
      const firewallBlocked = status === 403 && /cf-error-details/i.test(html) &&
        /you have been blocked|why have i been blocked|error(?:\s+code)?[\s:]*10(?:0[69]|20)\b/i.test(html.replace(/<[^>]+>/g, ' '));
      if (firewallBlocked) return 'BLOCKED';
      const title = (document.title || '').trim();
      const verificationTitle = !(/cf-error-details/i.test(html) &&
        /you have been blocked|why have i been blocked|error(?:\s+code)?[\s:]*10(?:0[69]|20)\b/i.test(html.replace(/<[^>]+>/g, ' '))) &&
        (/^(?:Just a moment(?:\.{3}|…)?\s*$|Attention Required!?\s*\|\s*Cloudflare\b)/i.test(title) ||
         (/cloudflare/i.test(html) && /^(?:请稍候|請稍候|请稍等|請稍等|しばらくお待ちください|잠시만 기다리세요|Un momento|Einen Moment|Один момент|لحظة واحدة)[\s.…!！]*$/i.test(title)));
      if (/(?:window\.)?_cf_chl_opt\s*=|\bid\s*=\s*["'](?:challenge-form|cf-challenge-running)["']/i.test(html) ||
          verificationTitle) return 'CONFIRM';
      const {selector, readySelector} = JSON.parse(payload).confirmation || {};
      let confirmationRequired = false;
      let _hiddenGate = false;
      try {
        const view = document.defaultView;
        const hiddenEl = el => {
          if (el.closest('[hidden]') || el.style?.display === 'none') return true;
          if (view && typeof view.getComputedStyle === 'function') {
            const style = view.getComputedStyle(el);
            if (style && (style.display === 'none' || style.visibility === 'hidden' || Number(style.opacity) === 0)) return true;
          }
          if (view && typeof el.getClientRects === 'function') {
            const rects = el.getClientRects();
            if (rects && rects.length === 0) return true;
          }
          return false;
        };
        const hasReady = !!(readySelector && document.querySelector(readySelector));
        if (!hasReady) {
          const tsSel = 'iframe[src^="https://challenges.cloudflare.com/"], .cf-turnstile, input[name="cf-turnstile-response"]';
          const hasTs = /challenges\.cloudflare\.com\/turnstile|\bcf-turnstile\b|name\s*=\s*["']cf-turnstile-response["']/i.test(html) ||
            !!document.querySelector(tsSel);
          if (hasTs) {
            const widgets = [...document.querySelectorAll(tsSel)];
            const anyVisible = widgets.length === 0 || widgets.some(el => (el.tagName === 'INPUT' && el.type === 'hidden') || !hiddenEl(el));
            const bodyText = (document.body && (document.body.innerText || document.body.textContent) || '').replace(/\s+/g, ' ').trim();
            if (anyVisible && bodyText.length < 1500 && document.querySelectorAll('article, video, audio').length === 0 &&
                document.querySelectorAll('a[href]').length < 25) return 'TURNSTILE';
          }
        }
        if (selector && document.querySelector(selector)) {
          _hiddenGate = hasReady && [...document.querySelectorAll(selector)].every(hiddenEl);
          confirmationRequired = !_hiddenGate;
        } else if (status >= 200 && status < 300 && readySelector && !hasReady) {
          return 'LOADING';
        }
      }
      catch { return JSON.stringify({error:'CONFIG'}); }
      const bytes = new TextEncoder().encode(html);
      if (bytes.length > 16777216) return JSON.stringify({error:'LIMIT'});
      const chunks = [];
      for (let i = 0; i < bytes.length; i += 32768)
        chunks.push(String.fromCharCode(...bytes.subarray(i, i + 32768)));
      return JSON.stringify({status, url:location.href, confirmationRequired, _hiddenGate,
        headers:{'content-type':'text/html; charset=utf-8'},bodyBase64:btoa(chunks.join(''))});
      """#
    view.callAsyncJavaScript(script, arguments: ["status": status, "payload": job.payload],
                             in: nil, in: .defaultClient) { [weak self] result in
      guard let self, !self.closed, self.generation == version, self.queue.first?.id == job.id else { return }
      if let raw = try? result.get() as? String {
        if raw == "BLOCKED" {
          self.rejectDocument(blocked: true, confirmation: false)
          return
        }
        if raw == "CONFIRM" || raw == "TURNSTILE" {
          let firstSeen = raw == "TURNSTILE" ? (turnstileSince ?? .now()) : turnstileSince
          let waitLimit = raw == "TURNSTILE" ? min(self.documentDeadline, (firstSeen ?? .now()) + 10) : self.documentDeadline
          if DispatchTime.now() < waitLimit {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) { [weak self] in
              guard let self, self.generation == version else { return }
              self.inspectDocument(job, stable: false, turnstileSince: firstSeen)
            }
            return
          }
          self.rejectDocument(blocked: false, confirmation: true)
          return
        }
        let loading = raw == "LOADING"
        if loading || (!stable && (200..<300).contains(self.status)) {
          guard DispatchTime.now() < self.documentDeadline else {
            self.close(#"{"error":"RECEIVE_TIMEOUT"}"#)
            return
          }
          DispatchQueue.main.asyncAfter(deadline: .now() + (loading ? 0.25 : 0.5)) { [weak self] in
            guard let self, self.generation == version else { return }
            self.inspectDocument(job, stable: !loading, turnstileSince: turnstileSince)
          }
          return
        }
        self.current = self.queue.removeFirst()
        self.finishRead(job.id, raw)
      } else {
        self.ready = true
        self.runNext()
      }
    }
  }

  private func inspectMediaDocument(until deadline: DispatchTime) {
    let version = generation
    let missingBootstrap = status == 404 && view.url == bootstrapURL
    let inspect = #"""
      const html = document.documentElement?.outerHTML || '';
      const blocked = /cf-error-details/i.test(html) &&
        /you have been blocked|why have i been blocked|error(?:\s+code)?[\s:]*10(?:0[69]|20)\b/i.test(html.replace(/<[^>]+>/g, ' '));
      if (status === 403 && blocked) return 'blocked';
      const title = (document.title || '').trim();
      const verifyTitle = !blocked && (/^(?:Just a moment(?:\.{3}|…)?\s*$|Attention Required!?\s*\|\s*Cloudflare\b)/i.test(title) ||
        (/cloudflare/i.test(html) && /^(?:请稍候|請稍候|请稍等|請稍等|しばらくお待ちください|잠시만 기다리세요|Un momento|Einen Moment|Один момент|لحظة واحدة)[\s.…!！]*$/i.test(title)));
      const tsSel = 'iframe[src^="https://challenges.cloudflare.com/"], .cf-turnstile, input[name="cf-turnstile-response"]';
      const bodyText = (document.body && (document.body.innerText || document.body.textContent) || '').replace(/\s+/g, ' ').trim();
      const turnstile = (/challenges\.cloudflare\.com\/turnstile|\bcf-turnstile\b|name\s*=\s*["']cf-turnstile-response["']/i.test(html) ||
        !!document.querySelector(tsSel)) && bodyText.length < 1500 &&
        document.querySelectorAll('article, video, audio').length === 0 && document.querySelectorAll('a[href]').length < 25;
      if (document.querySelector('#challenge-form,#cf-challenge-running') ||
          verifyTitle || /_cf_chl_opt\s*=/i.test(html) || turnstile) return 'confirm';
      return status < 400 && html.length > 0 ? 'ready' : 'error';
      """#
    view.callAsyncJavaScript(inspect, arguments: ["status": missingBootstrap ? 200 : status],
                                in: nil, in: .defaultClient) { [weak self] result in
      guard let self, !self.closed, version == self.generation else { return }
      let state = try? result.get() as? String
      if state == "confirm", DispatchTime.now() < deadline {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) { [weak self] in
          guard let self, !self.closed, version == self.generation else { return }
          self.inspectMediaDocument(until: deadline)
        }
        return
      }
      if state == "confirm" || state == "blocked" || (self.status >= 400 && !missingBootstrap) {
        self.rejectDocument(blocked: state == "blocked", confirmation: state == "confirm")
        return
      }
      guard state == "ready" else { self.close(#"{"error":"BLOCKED"}"#); return }
      DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in
        guard let self, !self.closed, version == self.generation, !self.view.isLoading else { return }
        self.ready = true
        self.runNext()
      }
    }
  }

  private func rejectDocument(blocked: Bool, confirmation: Bool) {
    let pending = queue
    queue.removeAll()
    close(#"{"error":"BLOCKED"}"#)
    for job in pending {
      guard let input = try? JSONSerialization.jsonObject(with: Data(job.payload.utf8)) as? [String: Any],
            let target = input["url"] as? String else { job.completion(#"{"error":"CONFIG"}"#); continue }
      let response: [String: Any] = ["url": target, "status": status,
        "firewallBlocked": blocked, "confirmationRequired": confirmation, "bodyBase64": ""]
      let bytes = try? JSONSerialization.data(withJSONObject: response)
      job.completion(bytes.map { String(decoding: $0, as: UTF8.self) } ?? #"{"error":"BLOCKED"}"#)
    }
  }

  func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
    navigationFailed(navigation, error)
  }

  func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!,
               withError error: Error) {
    navigationFailed(navigation, error)
  }

  private func navigationFailed(_ navigation: WKNavigation?, _ error: Error) {
    guard !closed, navigation === activeNavigation else { return }
    let code: String
    switch (error as? URLError)?.code {
    case .cancelled: code = "CANCELLED"
    case .cannotFindHost, .dnsLookupFailed: code = "DNS"
    case .timedOut: code = "RECEIVE_TIMEOUT"
    case .cannotConnectToHost, .networkConnectionLost, .notConnectedToInternet: code = "CONNECTION"
    case .secureConnectionFailed, .serverCertificateHasBadDate, .serverCertificateUntrusted,
         .serverCertificateHasUnknownRoot, .serverCertificateNotYetValid, .clientCertificateRejected,
         .clientCertificateRequired: code = "BLOCKED"
    default: code = "NETWORK"
    }
    close(#"{"error":"\#(code)"}"#)
  }

  func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
    close(#"{"error":"NETWORK"}"#)
  }

  private static let script = #"""
    const p = JSON.parse(payload);
    const controller = globalThis.controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), p.timeoutMs || 30000);
    try {
      const redirect = p.redirect === 'error' ? 'manual' : 'follow';
      const r = await fetch(p.url, {
        method: p.method, headers: p.headers, body: p.body ?? undefined,
        credentials: p.credentials || 'include', redirect,
        signal: controller.signal
      });
      if (redirect === 'manual' &&
          (r.type === 'opaqueredirect' || [301,302,303,307,308].includes(r.status))) {
        return JSON.stringify({error:'BLOCKED'});
      }
      const reader = r.body?.getReader();
      const chunks = [];
      let size = 0;
      while (reader) {
        const {done, value} = await reader.read();
        if (done) break;
        size += value.length;
        if (size > (p.maxBytes || 16777216)) {
          await reader.cancel();
          return JSON.stringify({error:'LIMIT'});
        }
        for (let i=0; i<value.length; i+=32768)
          chunks.push(String.fromCharCode(...value.subarray(i, i+32768)));
      }
      const body = chunks.join('');
      if (r.status === 403 && /cf-error-details/i.test(body) &&
          /you have been blocked|why have i been blocked|error(?:\s+code)?[\s:]*10(?:0[69]|20)\b/i.test(body.replace(/<[^>]+>/g, ' '))) {
        return JSON.stringify({status:403, url:r.url, headers:{}, bodyBase64:'', firewallBlocked:true});
      }
      const contentType = r.headers.get('content-type') || '';
      const html = /^text\/html\b/i.test(contentType);
      const selector = p.confirmation?.selector;
      const readySelector = p.confirmation?.readySelector;
      let text = '';
      if (html && body.length <= 2097152) {
        const charset = /(?:^|;)\s*charset\s*=\s*["']?([^;"'\s]+)/i.exec(contentType)?.[1];
        let decoder;
        try { decoder = new TextDecoder(charset); }
        catch { decoder = new TextDecoder(); }
        text = decoder.decode(Uint8Array.from(body, ch => ch.charCodeAt(0)));
      }
      const head = text.slice(0, 65536);
      const titleMatch = html && /<title[^>]*>([^<]*)<\/title>/i.exec(head)?.[1]?.trim();
      const verifyTitle = !!(titleMatch && (
        /^(?:Just a moment(?:\.{3}|…)?\s*$|Attention Required!?\s*\|\s*Cloudflare\b)/i.test(titleMatch) ||
        (/cloudflare/i.test(head) && /^(?:请稍候|請稍候|请稍等|請稍等|しばらくお待ちください|잠시만 기다리세요|Un momento|Einen Moment|Один момент|لحظة واحدة)[\s.…!！]*$/i.test(titleMatch))));
      const maybeTurnstile = html && /challenges\.cloudflare\.com\/turnstile|\bcf-turnstile\b|name\s*=\s*["']cf-turnstile-response["']/i.test(head);
      let doc = null;
      if (text && (selector || maybeTurnstile)) {
        doc = new DOMParser().parseFromString(text, 'text/html');
      }
      let turnstile = false;
      if (maybeTurnstile && doc) {
        let hasReady = false;
        if (readySelector) { try { hasReady = !!doc.querySelector(readySelector); } catch (_) {} }
        if (!hasReady) {
          const tsSel = 'iframe[src^="https://challenges.cloudflare.com/"], .cf-turnstile, input[name="cf-turnstile-response"]';
          const widgets = [...doc.querySelectorAll(tsSel)];
          const anyVisible = widgets.length === 0 || widgets.some(el =>
            (el.tagName === 'INPUT' && el.type === 'hidden') || !(el.closest('[hidden]') || el.style?.display === 'none'));
          const bodyText = (doc.body && (doc.body.innerText || doc.body.textContent) || '').replace(/\s+/g, ' ').trim();
          turnstile = anyVisible && bodyText.length < 1500 &&
            doc.querySelectorAll('article, video, audio').length === 0 && doc.querySelectorAll('a[href]').length < 25;
        }
      }
      const marked = r.headers.get('cf-mitigated') === 'challenge' ||
        (html && /_cf_chl_opt\s*=|\bid\s*=\s*["'](?:challenge-form|cf-challenge-running)["']/i.test(head)) ||
        turnstile;
      if (p.method === 'GET' && p.allowChallenge !== false && marked) {
        return JSON.stringify({_needsChallenge:true, _embeddedTurnstile:turnstile, status:r.status, url:r.url});
      }
      if (verifyTitle || marked) {
        return JSON.stringify({status:r.status, url:r.url, headers:{}, bodyBase64:'', confirmationRequired:true});
      }
      let confirmationRequired = false;
      let _hiddenGate = false;
      if (html && selector && doc) {
        try {
          if (doc.querySelector(selector)) {
            _hiddenGate = !!(readySelector && doc.querySelector(readySelector)) &&
              [...doc.querySelectorAll(selector)].every(el => el.closest('[hidden]') || el.style.display === 'none');
            confirmationRequired = !_hiddenGate;
          }
        } catch { return JSON.stringify({error:'CONFIG'}); }
      }
      return JSON.stringify({status:r.status, url:r.url, headers:Object.fromEntries(r.headers),
        bodyBase64:btoa(body), confirmationRequired, _hiddenGate});
    } catch (error) {
      return JSON.stringify({error:error.name === 'AbortError' ? 'RECEIVE_TIMEOUT' : 'NETWORK'});
    } finally { clearTimeout(timer); }
    """#
}
