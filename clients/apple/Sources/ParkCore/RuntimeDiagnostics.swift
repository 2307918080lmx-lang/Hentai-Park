import Foundation

public enum AppleDebugScope: Sendable { case off, currentLaunch, nextLaunch }
public struct AppleRuntimeReport: Sendable {
    public let active, scheduled, persistent, redacted: Bool
    public let text: String
    public var presentedText:String{
        #if os(macOS)
        let platform="macOS"
        #elseif os(iOS)
        let platform="iOS"
        #else
        let platform="Swift host"
        #endif
        // 非脱敏模式也不输出账号、设备名、路径、请求参数或任意错误原文。
        let header=redacted ? platform : platform+" "+String(ProcessInfo.processInfo.operatingSystemVersion.majorVersion)
        return text.isEmpty ? header : header+"\n"+text
    }
}
/// 诊断只接收封闭枚举，不接收地址、搜索词、会话、文件名或底层错误文本。
enum AppleReadStage: String, Sendable { case read, retry }
enum AppleReadOutcome: String, Sendable {
    case started, success, network, timeout, blocked, parse, storage, unavailable, confirmation, login, cancelled, configuration
    case dns, limit
    init(error: Error) {
        switch error {
        case is CancellationError, SourceFailure.Cancelled: self = .cancelled
        case SourceFailure.Network, SourceFailure.Connection: self = .network
        case SourceFailure.Dns: self = .dns
        case SourceFailure.Limit: self = .limit
        case SourceFailure.Timeout, SourceFailure.ReceiveTimeout: self = .timeout
        case SourceFailure.FirewallBlocked, SourceFailure.AccessDenied: self = .blocked
        case SourceFailure.Parse, SiteReadError.malformed: self = .parse
        case SourceFailure.Storage: self = .storage
        case SourceFailure.Configuration: self = .configuration
        case SourceFailure.ConfirmationRequired, SiteReadError.confirmation: self = .confirmation
        case SourceFailure.LoginRequired: self = .login
        default: self = .unavailable
        }
    }
}
actor AppleRuntimeDiagnostics {
    static let shared = AppleRuntimeDiagnostics()
    private struct State { var active = false; var scheduled = false; var persistent=false; var lines: [String] = []; var archiveFailed=false }
    private var states: [URL: State] = [:]
    private func prefs(_ root: URL) -> URL { root.appendingPathComponent("park/log_preferences.json") }
    private func read(_ root: URL) throws -> [String:Any] {
        let file = prefs(root)
        do {
            let info = try file.resourceValues(forKeys:[.fileSizeKey,.isSymbolicLinkKey,.isRegularFileKey])
            guard info.isSymbolicLink != true, info.isRegularFile == true, (info.fileSize ?? Int.max) <= 16384,
                  let value = try JSONSerialization.jsonObject(with: Data(contentsOf:file)) as? [String:Any] else { throw CocoaError(.fileReadCorruptFile) }
            return value
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile { return [:] }
    }
    private func setNext(_ root: URL, _ enabled: Bool) throws {
        var current = try read(root)
        current["debugNextLaunch"] = enabled
        try JSONSerialization.data(withJSONObject:current).write(to:prefs(root),options:.atomic)
    }
    func retain(_ root:URL,_ enabled:Bool) throws {
        try start(root)
        var current=try read(root)
        let archive=AppleDigestArchive(root)
        if !enabled {try archive.clear()}
        else if states[root]?.persistent == false {
            try archive.clear()
            for line in states[root]?.lines ?? [] {try archive.append(line)}
        }
        current["persistent"]=enabled
        try JSONSerialization.data(withJSONObject:current).write(to:prefs(root),options:.atomic)
        states[root]!.persistent=enabled;states[root]!.archiveFailed=false
    }
    func start(_ root: URL) throws {
        guard states[root] == nil else { return }
        var state=State()
        let preferences=try read(root)
        state.persistent=preferences["persistent"] as? Bool == true
        if !state.persistent {try AppleDigestArchive(root).clear()}
        if preferences["debugNextLaunch"] as? Bool == true {
            try setNext(root,false);state.active=true
        }
        states[root]=state
    }
    func set(_ root: URL, scope: AppleDebugScope) throws {
        try start(root)
        try setNext(root,scope == .nextLaunch)
        states[root]?.scheduled = scope == .nextLaunch
        states[root]?.active = scope == .currentLaunch
    }
    func record(_ root: URL, stage: AppleReadStage, outcome: AppleReadOutcome) {
        guard states[root]?.active == true else { return }
        let line="\(ISO8601DateFormatter().string(from: Date())) stage=\(stage.rawValue) outcome=\(outcome.rawValue)"
        if states[root]!.lines.count >= 2000 { states[root]!.lines.removeFirst() }
        states[root]!.lines.append(line)
        if states[root]!.persistent {
            do {try AppleDigestArchive(root).append(line);states[root]!.archiveFailed=false}
            catch {states[root]!.archiveFailed=true}
        }
    }
    func report(_ root: URL,redacted:Bool) throws -> AppleRuntimeReport {
        try start(root)
        let s=states[root]!
        if s.archiveFailed {throw CocoaError(.fileWriteUnknown)}
        let lines = s.persistent ? try AppleDigestArchive(root).recent() : s.lines
        return AppleRuntimeReport(active:s.active,scheduled:s.scheduled,persistent:s.persistent,redacted:redacted,text:lines.joined(separator:"\n"))
    }
}
public extension ProgressSession {
    func runtimeReport() async throws -> AppleRuntimeReport {
        struct Mode:Decodable,Sendable{let logMode:String?}
        let mode=try await preferences(Mode.self).logMode
        return try await AppleRuntimeDiagnostics.shared.report(directory,redacted:mode=="redacted")
    }
    func setRedactedLogs(_ enabled:Bool) async throws{
        try await run{store,_ in try store.savePreference(name:"logMode",json:enabled ? "\"redacted\"" : "\"full\"")}
    }
    func setDebugScope(_ scope: AppleDebugScope) async throws { try await AppleRuntimeDiagnostics.shared.set(directory,scope:scope) }
    func setLogRetention(_ enabled:Bool) async throws {try await AppleRuntimeDiagnostics.shared.retain(directory,enabled)}
}
