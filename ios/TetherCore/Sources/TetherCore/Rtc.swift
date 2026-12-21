import Foundation

/// The WebRTC carrier's signaling (protocol/REMOTE.md §6, `tether-rtc/1`), the Swift twin of
/// `android/core/.../remote/Rtc.kt`. The server relays these text frames verbatim and never parses
/// them; they carry SDP, ICE candidates and one path decision, never a Tether record or a key.
public struct RtcSignal: Equatable, Sendable {
    public enum Kind: String, Sendable {
        case offer, answer, ice, use, bye
    }

    public enum Path: String, Sendable {
        case dataChannel = "dc"
        case webSocket = "ws"
    }

    public static let version = 1
    public static let maxSDP = 12_000
    public static let maxCandidate = 512
    public static let maxMid = 32
    /// The server closes a socket whose text frame is over 16 KiB; keep JSON overhead below it.
    public static let maxText = 15_000

    public var kind: Kind
    public var sdp: String?
    public var candidate: String?
    public var sdpMid: String?
    public var sdpMLineIndex: Int
    public var path: Path?

    public init(kind: Kind, sdp: String? = nil, candidate: String? = nil, sdpMid: String? = nil,
                sdpMLineIndex: Int = 0, path: Path? = nil) {
        self.kind = kind
        self.sdp = sdp
        self.candidate = candidate
        self.sdpMid = sdpMid
        self.sdpMLineIndex = sdpMLineIndex
        self.path = path
    }

    public var isValid: Bool {
        switch kind {
        case .offer, .answer:
            guard let sdp, !sdp.isEmpty, sdp.unicodeScalars.count <= Self.maxSDP else { return false }
            return true
        case .ice:
            guard let candidate, !candidate.isEmpty, candidate.unicodeScalars.count <= Self.maxCandidate else {
                return false
            }
            return (sdpMid?.unicodeScalars.count ?? 0) <= Self.maxMid
        case .use:
            return path != nil
        case .bye:
            return true
        }
    }

    /// The JSON text frame, or nil when this signal is not one the protocol can carry.
    public func encode() -> String? {
        guard isValid else { return nil }
        var object: [String: Any] = ["t": "rtc", "v": Self.version, "kind": kind.rawValue]
        if let sdp { object["sdp"] = sdp }
        if let candidate { object["candidate"] = candidate }
        if let sdpMid { object["mid"] = sdpMid }
        if kind == .ice, sdpMLineIndex > 0 { object["mline"] = sdpMLineIndex }
        if let path { object["path"] = path.rawValue }
        guard JSONSerialization.isValidJSONObject(object),
              let data = try? JSONSerialization.data(withJSONObject: object, options: [.sortedKeys]) else {
            return nil
        }
        return String(decoding: data, as: UTF8.self)
    }

    /// Nil for anything that is not a valid `tether-rtc/1` message.
    public static func parse(_ text: String) -> RtcSignal? {
        guard text.unicodeScalars.count <= maxText, text.contains("\"rtc\"") else { return nil }
        guard let data = text.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
        guard object["t"] as? String == "rtc" else { return nil }
        guard (object["v"] as? NSNumber)?.intValue == version else { return nil }
        guard let kindText = object["kind"] as? String, let kind = Kind(rawValue: kindText) else { return nil }
        var path: Path?
        if let pathText = object["path"] as? String {
            guard let parsed = Path(rawValue: pathText) else { return nil }
            path = parsed
        }
        let signal = RtcSignal(
            kind: kind,
            sdp: (object["sdp"] as? String).flatMap { $0.isEmpty ? nil : $0 },
            candidate: (object["candidate"] as? String).flatMap { $0.isEmpty ? nil : $0 },
            sdpMid: (object["mid"] as? String).flatMap { $0.isEmpty ? nil : $0 },
            sdpMLineIndex: max((object["mline"] as? NSNumber)?.intValue ?? 0, 0),
            path: path
        )
        return signal.isValid ? signal : nil
    }
}

/// Which carrier carries this session's records (protocol/REMOTE.md §6). The Swift twin of the
/// Kotlin `RtcPathPolicy`: the gateway decides once and announces it, the client obeys, and a
/// session never switches carriers in the middle (sealed records carry a strict counter, so a
/// different pipe means a new Tether handshake).
public struct RtcPathPolicy: Sendable {
    public enum Role: Sendable { case gateway, client }
    public enum Path: Sendable { case pending, dataChannel, webSocket }

    public let role: Role
    public let deadlineMs: Int64
    private var startedAt: Int64?
    private var decided: Path = .pending
    private var announced = false

    public private(set) var dataChannelOpen = false
    public private(set) var dataChannelFailed = false

    public init(role: Role, deadlineMs: Int64 = 4_000) {
        self.role = role
        self.deadlineMs = deadlineMs
    }

    public mutating func onPeerJoined(nowMs: Int64) {
        startedAt = nowMs
        decided = .pending
        announced = false
        dataChannelOpen = false
        dataChannelFailed = false
    }

    public mutating func onDataChannelOpen(nowMs: Int64) {
        guard startedAt != nil else { return }
        dataChannelOpen = true
        // A channel that opens after the gateway fell back changes nothing: the session's records
        // are already on the relay, and sealed records cannot move pipes mid-session.
        if role == .gateway, decided == .pending { decided = .dataChannel }
    }

    public mutating func onDataChannelFailed(nowMs: Int64) {
        guard startedAt != nil else { return }
        dataChannelFailed = true
        dataChannelOpen = false
        if role == .gateway {
            decided = .webSocket
            // A channel lost mid-session falls back on a new announcement: the client obeyed `use dc`.
            announced = false
        }
    }

    /// This side has no carrier at all — no framework in this build, no TURN credentials — so the
    /// session uses the relay at once, without waiting for the deadline.
    public mutating func noCarrier() {
        guard startedAt != nil else { return }
        dataChannelFailed = true
        dataChannelOpen = false
        decided = .webSocket
        if role == .gateway { announced = false }
    }

    /// The gateway's `use` announcement; a client applies it, a gateway ignores it. A decision that
    /// arrives after the deadline cannot move a session already on the relay.
    public mutating func onDecision(_ path: RtcSignal.Path, nowMs: Int64) {
        guard role == .client else { return }
        guard self.path(nowMs: nowMs) == .pending else { return }
        decided = path == .dataChannel ? .dataChannel : .webSocket
    }

    public func path(nowMs: Int64) -> Path {
        if decided != .pending { return decided }
        guard let startedAt else { return .webSocket }
        return nowMs - startedAt >= deadlineMs ? .webSocket : .pending
    }

    /// Gateway only: the decision to announce exactly once.
    public mutating func announcement(nowMs: Int64) -> RtcSignal.Path? {
        guard role == .gateway else { return nil }
        let current = path(nowMs: nowMs)
        guard current != .pending, !announced else { return nil }
        announced = true
        return current == .dataChannel ? .dataChannel : .webSocket
    }

    public mutating func reset() {
        startedAt = nil
        decided = .pending
        announced = false
        dataChannelOpen = false
        dataChannelFailed = false
    }
}
