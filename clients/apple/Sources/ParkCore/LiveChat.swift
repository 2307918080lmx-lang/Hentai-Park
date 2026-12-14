import Foundation

public enum DanmakuArea: String, CaseIterable, Sendable {
    case topQuarter, topHalf, bottomHalf, full

    public var fraction: Double {
        switch self {
        case .topQuarter: return 0.25
        case .topHalf, .bottomHalf: return 0.5
        case .full: return 1
        }
    }
}

public struct DanmakuQueue: Sendable {
    public struct Flight: Identifiable, Sendable {
        public let id: UUID
        public let text: String
        public let lane: Int
        let start: TimeInterval
        let width: Double

        public func x(at time: TimeInterval, viewport: Double, reduceMotion: Bool) -> Double {
            reduceMotion ? 0 : viewport - (time - start) * 85
        }
    }

    public init() {}
    public private(set) var flights: [Flight] = []
    private var pending: [(text: String, time: TimeInterval)] = []
    public var isEmpty: Bool { flights.isEmpty && pending.isEmpty }

    public mutating func resetLanes() {
        flights.removeAll()
    }

    public mutating func append(_ rows: [ChatMessage], at time: TimeInterval) {
        for row in rows.suffix(24) {
            let display = row.author.isEmpty ? row.text : row.author + " · " + row.text
            let singleLine = display.components(separatedBy: .newlines).joined(separator: " ")
            pending.append((singleLine, time))
        }
        pending.removeFirst(max(0, pending.count - 24))
    }

    public mutating func advance(at time: TimeInterval, viewport: Double, lanes: Int, gap: Double,
                                 reduceMotion: Bool, measure: (String) -> Double) {
        pending.removeAll { time - $0.time >= 4 }
        flights.removeAll { flight in
            if reduceMotion { return time - flight.start >= 4 }
            return flight.x(at: time, viewport: viewport, reduceMotion: false) + flight.width <= 0
        }
        guard viewport > 0 else { return }
        for lane in 0..<min(16, max(0, lanes)) {
            if pending.isEmpty || flights.count >= 16 { break }
            if flights.contains(where: { flight in
                flight.lane == lane && (reduceMotion ||
                    flight.x(at: time, viewport: viewport, reduceMotion: false) + flight.width + gap > viewport)
            }) { continue }
            let item = pending.removeFirst()
            flights.append(Flight(id: UUID(), text: item.text, lane: lane, start: time, width: measure(item.text)))
        }
    }
}

public enum LiveChatEvent: Sendable {
    case connected
    case messages([ChatMessage])
}

private final class ChatSink: LiveChatOutput {
    let events: AsyncThrowingStream<LiveChatEvent, Error>.Continuation

    init(_ events: AsyncThrowingStream<LiveChatEvent, Error>.Continuation) { self.events = events }
    func connected() { events.yield(.connected) }
    func messages(rows: [ChatMessage]) { events.yield(.messages(rows)) }
}

extension ProgressSession {
    public func liveChatArea(_ library: SourceLibrary, source: String) async throws -> DanmakuArea? {
        struct Manifest: Decodable {
            struct Capabilities: Decodable { let liveChat: Bool? }
            let category: String
            let capabilities: Capabilities
        }
        struct Settings: Decodable, Sendable { let danmakuArea: String? }
        let root = directory
        let supported = try await run { _, request in
            let raw = try library.service(directory: root, request: request)
                .sourceManifest(source: source, request: request)
            let manifest = try JSONDecoder().decode(Manifest.self, from: Data(raw.utf8))
            return manifest.category == "live" && manifest.capabilities.liveChat == true
        }
        guard supported else { return nil }
        let saved = try await preferences(Settings.self)
        return saved.danmakuArea.flatMap(DanmakuArea.init(rawValue:)) ?? .topHalf
    }

    public func saveDanmakuArea(_ area: DanmakuArea) async throws {
        let value = String(decoding: try JSONEncoder().encode(area.rawValue), as: UTF8.self)
        try await run { store, _ in try store.savePreference(name: "danmakuArea", json: value) }
    }

    public func liveChat(_ library: SourceLibrary, key: ChapterKey) -> AsyncThrowingStream<LiveChatEvent, Error> {
        let root = directory
        return AsyncThrowingStream(bufferingPolicy: .bufferingNewest(8)) { events in
            let listener = Task {
                do {
                    try await self.run { _, request in
                        try library.service(directory: root, request: request)
                            .listenLiveChat(source: key.source, work: key.workId, request: request, output: ChatSink(events))
                    }
                    events.finish()
                } catch { events.finish(throwing: error) }
            }
            events.onTermination = { _ in listener.cancel() }
        }
    }
}
