import ParkCore
import SwiftUI
import WebKit

private enum VerificationState: Error { case pending }
private enum VisitResult: Error { case dismissed, reviewed }
func siteMessage(_ error: Error) -> String {
  switch error {
  case VisitResult.dismissed: return "已取消"
  case VisitResult.reviewed: return "请核对原站操作结果"
  case SourceFailure.FirewallBlocked: return "站点拒绝了当前网络的访问，请更换网络或代理后重试"
  case SourceFailure.AccessDenied: return "访问受限，请在原站检查权限"
  case SourceFailure.Timeout, SourceFailure.ReceiveTimeout: return "请求超时"
  case SourceFailure.Network, SourceFailure.Connection: return "网络连接失败"
  case SourceFailure.Dns: return "无法解析站点域名"
  case SourceFailure.Limit: return "响应大小超出限制"
  case SourceFailure.Configuration: return "请求参数无效"
  case SourceFailure.LoginRequired: return "这个站点需要登录后才能浏览"
  case SourceFailure.ConfirmationRequired: return "站点需要在浏览器中确认后访问"
  case SourceFailure.Cancelled, is CancellationError: return "请求已取消"
  case SourceFailure.Storage: return "无法读取文件，请重试"
  case SourceFailure.Parse, SiteReadError.malformed, is DecodingError: return "站点返回了无效结果"
  default: return "站点加载失败，请重试"
  }
}

@MainActor final class SitePrompt: ObservableObject {
  struct Visit: Identifiable {
    let id: UUID
    let read: ManualRead
  }
  private struct Pending {
    let id: UUID
    let read: ManualRead
    let origin: String?
    let startedAt: Date
    let response: CheckedContinuation<ManualRead, Error>
  }
  @Published var visit: Visit?
  private var active: Pending?
  private var queue: [Pending] = []
  private var verifiedAtByOrigin: [String: Date] = [:]
  private var dismissedAtByOrigin: [String: Date] = [:]

  private func originKey(_ raw: String) -> String? {
    guard let url = URL(string: raw), let scheme = url.scheme?.lowercased(),
          let host = url.host?.lowercased() else { return nil }
    return "\(scheme)://\(host)"
  }

  func perform<T>(_ call: (ManualRead?) async throws -> T) async throws -> T {
    let startedAt = Date()
    do { return try await call(nil) } catch SiteReadError.confirmation(let read) {
      let id = UUID()
      let origin = originKey(read.url())
      let choice: ManualRead = try await withTaskCancellationHandler {
        try Task.checkCancellation()
        return try await withCheckedThrowingContinuation { response in
          let item = Pending(id: id, read: read, origin: origin, startedAt: startedAt, response: response)
          enqueue(item)
        }
      } onCancel: {
        Task { @MainActor in self.cancel(id) }
      }
      try Task.checkCancellation()
      return try await call(choice)
    }
  }

  private func enqueue(_ item: Pending) {
    if active != nil {
      queue.append(item)
      return
    }
    presentOrResolve(item)
  }

  private func presentOrResolve(_ item: Pending) {
    if let origin = item.origin {
      if let verifiedAt = verifiedAtByOrigin[origin], verifiedAt >= item.startedAt, item.read.canReadAgain() {
        item.response.resume(returning: item.read)
        advance()
        return
      }
      if let dismissedAt = dismissedAtByOrigin[origin], dismissedAt >= item.startedAt {
        item.response.resume(throwing: VisitResult.dismissed)
        advance()
        return
      }
    }
    active = item
    visit = Visit(id: item.id, read: item.read)
  }

  private func advance() {
    guard active == nil, !queue.isEmpty else { return }
    let next = queue.removeFirst()
    presentOrResolve(next)
  }

  private func cancel(_ id: UUID) {
    if let idx = queue.firstIndex(where: { $0.id == id }) {
      let removed = queue.remove(at: idx)
      removed.response.resume(throwing: VisitResult.dismissed)
      return
    }
    finish(id, replay: false)
  }

  func finish(_ id: UUID, replay: Bool, reviewed: Bool = false) {
    guard let current = active, current.id == id else { return }
    active = nil
    visit = nil
    let now = Date()
    if let origin = current.origin {
      if replay && current.read.canReadAgain() {
        verifiedAtByOrigin[origin] = now
      } else if !reviewed {
        dismissedAtByOrigin[origin] = now
      }
    }
    if replay && current.read.canReadAgain() {
      current.response.resume(returning: current.read)
    } else {
      current.response.resume(throwing: reviewed ? VisitResult.reviewed : VisitResult.dismissed)
    }
    advance()
  }
}

extension View {
  @MainActor func siteConfirmation(_ prompt: SitePrompt, tr: @escaping (String) -> String)
    -> some View
  {
    modifier(SiteVisitSheet(prompt: prompt, tr: tr))
  }
}

@MainActor private struct SiteVisitSheet: ViewModifier {
  @ObservedObject var prompt: SitePrompt
  let tr: (String) -> String
  @Environment(\.privacyObscured) var obscured
  func body(content: Content) -> some View {
    content.sheet(
      item: Binding(
        get: { prompt.visit },
        set: { value in
          if value == nil, let visit = prompt.visit { prompt.finish(visit.id, replay: false) }
        })
    ) { visit in
      SiteVisit(
        visit: visit, tr: tr,
        finish: { replay, reviewed in prompt.finish(visit.id, replay: replay, reviewed: reviewed) }
      )
      .opacity(obscured ? 0 : 1).accessibilityHidden(obscured)
    }.onChange(of: obscured) { hidden in
      if hidden, let visit = prompt.visit { prompt.finish(visit.id, replay: false) }
    }
  }
}

/// Cookie 只在本次用户确认窗口与核心授权的原站之间同步。
@MainActor final class VerificationWindow: ObservableObject {
  private let read: ManualRead?
  private let playback: PlaybackConfirmation?
  private var session: SiteDocumentSession?
  private weak var view: WKWebView?

  init(_ read: ManualRead) { self.read = read; playback = nil }
  init(playback: PlaybackConfirmation) { read = nil; self.playback = playback }
  var address: String { read?.url() ?? playback?.url ?? "" }
  var canResume: Bool { read?.canReadAgain() ?? playback?.session.active() ?? false }

  func prepare(_ view: WKWebView, url: URL) async throws -> URLRequest {
    self.view = view
    guard canResume else { throw CancellationError() }
    guard let grant = try read?.session(request: Request()) ?? playback?.session else { throw CancellationError() }
    guard grant.allows(address: url.absoluteString) else { throw SiteReadError.malformed }
    view.customUserAgent = grant.userAgent()
    for row in try grant.forWebview() {
      guard let url = URL(string: row.address) else { throw SiteReadError.malformed }
      for cookie in HTTPCookie.cookies(withResponseHeaderFields: ["Set-Cookie": row.header], for: url) {
        await view.configuration.websiteDataStore.httpCookieStore.setCookie(cookie)
      }
    }
    guard self.view === view, canResume, grant.active() else { throw CancellationError() }
    var request = URLRequest(url: url)
    for (name, value) in try grant.requestHeaders() {
      request.setValue(value, forHTTPHeaderField: name)
    }
    session = grant
    return request
  }

  func close() {
    view = nil
    session = nil
  }

  func commit() async throws {
    guard let view, !view.isLoading, let url = view.url, let session,
          session.allows(address: url.absoluteString), let host = url.host?.lowercased()
    else { throw SiteReadError.malformed }
    let jar = view.configuration.websiteDataStore.httpCookieStore
    let challenge = try await view.evaluateJavaScript(
      #"!!document.querySelector('form#challenge-form, #cf-challenge-running') || !!window._cf_chl_opt"#)
    if challenge as? Bool == true { throw VerificationState.pending }
    let cookies: [HTTPCookie] = await withCheckedContinuation { done in
      jar.getAllCookies { done.resume(returning: $0) }
    }
    let rows = SiteWindowCookies.headers(cookies, host: host, url: url)
    let userAgent = try await view.evaluateJavaScript("navigator.userAgent", in: nil, in: .defaultClient)
    guard let userAgent = userAgent as? String, self.view === view, !view.isLoading, view.url == url, canResume
    else { throw SiteReadError.malformed }
    try session.finishVerification(address: url.absoluteString, cookies: rows, userAgent: userAgent)
  }
}

@MainActor struct SiteVisit: View {
  let tr: (String) -> String
  let finish: (Bool, Bool) -> Void
  @StateObject private var window: VerificationWindow
  @State private var committing = false
  @State private var message: String?
  init(visit: SitePrompt.Visit, tr: @escaping (String) -> String, finish: @escaping (Bool, Bool) -> Void) {
    self.tr = tr
    self.finish = finish
    _window = StateObject(wrappedValue: VerificationWindow(visit.read))
  }
  init(playback: PlaybackConfirmation, tr: @escaping (String) -> String, finish: @escaping (Bool) -> Void) {
    self.tr = tr
    self.finish = { resume, _ in finish(resume) }
    _window = StateObject(wrappedValue: VerificationWindow(playback: playback))
    _opened = State(initialValue: true)
  }
  @State private var opened = false
  @State private var ready = false
  @State private var failed = false
  var body: some View {
    VStack {
      if let url = URL(string: window.address), let host = url.host {
        Text(host).font(.headline)
        if opened {
          IsolatedSitePage(policy: .verification(url), verification: window, ready: $ready, failed: $failed)
          if failed { Text(tr("站点加载失败，请重试")) }
          if let message { Text(tr(message)) }
          let replay = window.canResume
          Button(tr(replay ? "重新读取原内容" : "完成")) {
            guard replay else { finish(false, true); return }
            committing = true
            Task {
              defer { committing = false }
              do { try await window.commit(); finish(true, true) }
              catch VerificationState.pending { message = "站点验证暂未完成" }
              catch { message = "站点加载失败，请重试" }
            }
          }.disabled(!ready || failed || committing)
        } else {
          Button(tr("打开原站")) { opened = true }
        }
      }
      Button(tr("取消")) { finish(false, false) }
    }.padding()
  }
}
