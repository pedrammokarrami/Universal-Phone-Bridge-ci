import Foundation

/// One STUN/TURN server as `POST /v1/turn` describes it, free of any WebRTC type so it can be
/// tested everywhere (Linux CI included).
public struct IceServerConfig: Equatable, Sendable {
    public var url: String
    public var username: String?
    public var password: String?

    public init(url: String, username: String? = nil, password: String? = nil) {
        self.url = url
        self.username = username
        self.password = password
    }
}

/// The TURN/STUN credentials of `POST /v1/turn` (protocol/REMOTE.md §2): coturn's REST style, one
/// username/password pair for every URL, valid for `ttlSeconds`. STUN needs none.
public enum TurnConfig {
    public static let maxURL = 512

    /// Empty when the answer carries no usable URL (then the session stays on the relay).
    public static func parse(_ data: Data) -> [IceServerConfig] {
        guard let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let urls = object["urls"] as? [String] else { return [] }
        let username = (object["username"] as? String).flatMap { $0.isEmpty ? nil : $0 }
        let password = (object["password"] as? String).flatMap { $0.isEmpty ? nil : $0 }
        var out: [IceServerConfig] = []
        for raw in urls {
            let url = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !url.isEmpty, url.unicodeScalars.count <= maxURL else { continue }
            let scheme = url.split(separator: ":", maxSplits: 1).first.map { $0.lowercased() } ?? ""
            guard scheme == "turn" || scheme == "turns" || scheme == "stun" || scheme == "stuns" else { continue }
            // A TURN URL without credentials would only produce failing allocations.
            if scheme.hasPrefix("turn"), username == nil || password == nil { continue }
            out.append(IceServerConfig(url: url,
                                       username: scheme.hasPrefix("turn") ? username : nil,
                                       password: scheme.hasPrefix("turn") ? password : nil))
        }
        return out
    }
}

/// The WebRTC carrier of one remote session, behind a small interface: `TetherLink` picks the
/// path and moves the sealed records, and never talks to the stack itself. The app provides the
/// implementation (`RemoteWebRTC`, behind `#if canImport(WebRTC)`); without one, the session stays
/// on the WebSocket relay and nothing else changes.
public protocol RemoteDataCarrier: AnyObject {
    var state: String { get }
    var onOpen: (() -> Void)? { get set }
    var onMessage: ((Data) -> Void)? { get set }
    var onClosed: ((String) -> Void)? { get set }
    var onFailed: ((String) -> Void)? { get set }
    var onState: ((String) -> Void)? { get set }
    /// Relay one `tether-rtc/1` text frame to the other peer; false when it could not be sent.
    var onSignal: ((String) -> Bool)? { get set }

    func start(iceServers: [IceServerConfig], offer: Bool)
    func accept(_ signal: RtcSignal)
    func send(_ data: Data) -> Bool
    func restartIce()
    func close()
}
