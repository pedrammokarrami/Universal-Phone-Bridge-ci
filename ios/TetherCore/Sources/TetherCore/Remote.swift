import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

/// Which carrier carries the Tether record stream (protocol/TRANSPORT.md).
public enum Carrier: String, Sendable {
    case none, local, remote
}

/// Remote pairing data added to the Tether pairing link (protocol/REMOTE.md §1):
/// `tether://pair?c=…&relay=<https URL>&room=<room>&secret=<secret>`.
/// The existing Tether reader (`PairingCode.parse`) still accepts the extended
/// link and ignores the extra query items.
public struct RemotePairing: Equatable, Sendable {
    public static let roomLength = 22
    public static let secretLength = 43
    public static let maxRelayLength = 200
    public var relay: String
    public var room: String
    public var secret: String

    public init(relay: String, room: String, secret: String) {
        self.relay = relay
        self.room = room
        self.secret = secret
    }

    /// 16 random bytes, base64url without padding.
    public static func validRoom(_ room: String) -> Bool {
        room.unicodeScalars.count == roomLength && allowed(room)
    }

    /// 32 random bytes, base64url without padding.
    public static func validSecret(_ secret: String) -> Bool {
        secret.unicodeScalars.count == secretLength && allowed(secret)
    }

    private static func allowed(_ s: String) -> Bool {
        s.unicodeScalars.allSatisfy { s in
            let v = s.value
            return (v >= 0x41 && v <= 0x5A) || (v >= 0x61 && v <= 0x7A) || (v >= 0x30 && v <= 0x39) ||
                v == 0x2D || v == 0x5F
        }
    }

    private static func isAlnum(_ s: UnicodeScalar) -> Bool {
        let v = s.value
        return (v >= 0x41 && v <= 0x5A) || (v >= 0x61 && v <= 0x7A) || (v >= 0x30 && v <= 0x39)
    }

    /// An https origin only: no path, query, fragment or credentials, no IPv6
    /// literals. A single trailing slash is removed; the host is lower-cased.
    public static func normalizeRelay(_ value: String) -> String? {
        let raw = value.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !raw.isEmpty, raw.unicodeScalars.count <= maxRelayLength else { return nil }
        guard raw.lowercased().hasPrefix("https://") else { return nil }
        var rest = String(raw.dropFirst("https://".count))
        if rest.hasSuffix("/") { rest.removeLast() }
        guard !rest.isEmpty else { return nil }
        let scalars = Array(rest.unicodeScalars)
        for s in scalars {
            let v = s.value
            if v == 0x2F || v == 0x3F || v == 0x23 || v == 0x40 || v == 0x5B || v == 0x5D ||
                v == 0x20 || v == 0x09 || v == 0x0A || v == 0x0D {
                return nil
            }
        }
        let colons = scalars.filter { $0.value == 0x3A }.count
        guard colons <= 1 else { return nil }
        let colonIndex = scalars.firstIndex { $0.value == 0x3A }
        let hostScalars = colonIndex.map { Array(scalars[..<$0]) } ?? scalars
        let portScalars = colonIndex.map { Array(scalars[scalars.index(after: $0)...]) } ?? []
        guard !hostScalars.isEmpty, hostScalars.count <= 253 else { return nil }
        guard let first = hostScalars.first, let last = hostScalars.last, isAlnum(first), isAlnum(last) else { return nil }
        guard hostScalars.allSatisfy({ isAlnum($0) || $0.value == 0x2D || $0.value == 0x2E }) else { return nil }

        var port = -1
        if colonIndex != nil {
            guard !portScalars.isEmpty, portScalars.count <= 5,
                  portScalars.allSatisfy({ $0.value >= 0x30 && $0.value <= 0x39 }) else { return nil }
            let text = String(decoding: portScalars.map { UInt8($0.value) }, as: UTF8.self)
            guard let parsed = Int(text), parsed >= 1, parsed <= 65535 else { return nil }
            port = parsed
        }
        let hostBytes: [UInt8] = hostScalars.map { s in
            let v = s.value
            return UInt8(v >= 0x41 && v <= 0x5A ? v + 32 : v)
        }
        let host = String(decoding: hostBytes, as: UTF8.self)
        return "https://" + host + (port > 0 ? ":\(port)" : "")
    }

    /// RFC 3986 unreserved characters stay as they are; every other byte is %HH.
    public static func percentEncode(_ value: String) -> String {
        let hex = Array("0123456789ABCDEF".utf8)
        var bytes: [UInt8] = []
        for b in value.utf8 {
            let unreserved = (b >= 0x41 && b <= 0x5A) || (b >= 0x61 && b <= 0x7A) || (b >= 0x30 && b <= 0x39) ||
                b == 0x2D || b == 0x2E || b == 0x5F || b == 0x7E
            if unreserved {
                bytes.append(b)
            } else {
                bytes.append(0x25)
                bytes.append(hex[Int(b >> 4)])
                bytes.append(hex[Int(b & 0x0F)])
            }
        }
        return String(decoding: bytes, as: UTF8.self)
    }

    private static func hexValue(_ b: UInt8) -> Int? {
        switch b {
        case 0x30...0x39: return Int(b - 0x30)
        case 0x41...0x46: return Int(b - 0x41 + 10)
        case 0x61...0x66: return Int(b - 0x61 + 10)
        default: return nil
        }
    }

    /// Strict percent-decoding as UTF-8; nil for a bad escape or bad UTF-8.
    public static func percentDecode(_ value: String) -> String? {
        let bytes = Array(value.utf8)
        var out: [UInt8] = []
        var i = 0
        while i < bytes.count {
            let b = bytes[i]
            if b == 0x25 {
                guard i + 2 < bytes.count, let hi = hexValue(bytes[i + 1]), let lo = hexValue(bytes[i + 2]) else { return nil }
                out.append(UInt8((hi << 4) | lo))
                i += 3
            } else {
                out.append(b)
                i += 1
            }
        }
        return String(bytes: out, encoding: .utf8)
    }

    /// Reads the remote items from a Tether pair link; nil when anything is missing or invalid.
    public static func parse(_ link: String) -> RemotePairing? {
        let text = link.trimmingCharacters(in: .whitespacesAndNewlines)
        guard PairingCode.isPairLink(text), PairingCode.parse(text) != nil else { return nil }
        guard let qIndex = text.firstIndex(of: "?") else { return nil }
        let query = String(text[text.index(after: qIndex)...])
        if query.isEmpty { return nil }
        var values: [String: String] = [:]
        for item in query.split(separator: "&", omittingEmptySubsequences: true) {
            guard let eq = item.firstIndex(of: "=") else { continue }
            let keyRaw = String(item[..<eq])
            let valueRaw = String(item[item.index(after: eq)...])
            guard let key = percentDecode(keyRaw), let value = percentDecode(valueRaw) else { return nil }
            if key == "relay" || key == "room" || key == "secret" {
                if values[key] != nil { return nil }
                values[key] = value
            }
        }
        guard let relayValue = values["relay"], let relay = normalizeRelay(relayValue),
              let room = values["room"], let secret = values["secret"],
              validRoom(room), validSecret(secret) else { return nil }
        return RemotePairing(relay: relay, room: room, secret: secret)
    }

    /// True when a pairing link carries remote items (so an invalid value must not silently pair locally).
    public static func hasRemoteItems(_ link: String) -> Bool {
        let text = link.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let q = text.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false).dropFirst().first else {
            return false
        }
        return q.split(separator: "&").contains { item in
            let raw = item.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? ""
            let key = percentDecode(raw) ?? raw
            return key == "relay" || key == "room" || key == "secret"
        }
    }

    /// The Tether pair link with the three remote items added, or nil when it is not one.
    public static func withRemote(_ pairLink: String, remote: RemotePairing) -> String? {
        let text = pairLink.trimmingCharacters(in: .whitespacesAndNewlines)
        guard PairingCode.isPairLink(text), PairingCode.parse(text) != nil else { return nil }
        guard let relay = normalizeRelay(remote.relay), validRoom(remote.room), validSecret(remote.secret) else {
            return nil
        }
        if let q = text.firstIndex(of: "?") {
            let query = String(text[text.index(after: q)...])
            for item in query.split(separator: "&") {
                let key = String(item.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false).first ?? "")
                if key == "relay" || key == "room" || key == "secret" { return nil }
            }
        }
        return text + "&relay=" + percentEncode(relay) + "&room=" + remote.room + "&secret=" + remote.secret
    }
}

/// Remote authentication values and their public checks (protocol/REMOTE.md §2, §7).
public enum RemoteAuth {
    public static let ticketLength = 43

    public static func validRoom(_ room: String) -> Bool { RemotePairing.validRoom(room) }
    public static func validSecret(_ secret: String) -> Bool { RemotePairing.validSecret(secret) }

    /// A PushKit token: 32–100 bytes, written as 64–200 hex characters.
    public static func validPushToken(_ token: String) -> Bool {
        guard token.unicodeScalars.count >= 64, token.unicodeScalars.count <= 200,
              token.unicodeScalars.count % 2 == 0 else { return false }
        return token.utf8.allSatisfy { b in
            (b >= 0x30 && b <= 0x39) || (b >= 0x41 && b <= 0x46) || (b >= 0x61 && b <= 0x66)
        }
    }

    /// SHA-256 of the 32 decoded secret bytes, as the signaling server stores it.
    public static func secretHash(_ secret: String) -> Data? {
        guard validSecret(secret), let raw = Data(base64URL: secret), raw.count == 32 else { return nil }
        return Data(SHA256.hash(data: raw))
    }

    public static func secretHashHex(_ secret: String) -> String? { secretHash(secret)?.hex }
}

/// Local-first transport choice (protocol/TRANSPORT.md "Priority"). Pure logic,
/// so both apps and the tests share the same rule:
/// - a local link is always preferred;
/// - remote starts only after local has been gone for `remoteAfterMs`;
/// - an active call keeps its transport: remote is not closed until the call ends;
/// - once local is back, remote closes only when no call is up and the link has
///   been quiet for `remoteQuietMs`.
public struct TransportPolicy: Sendable {
    public let remoteAfterMs: Int64
    public let remoteQuietMs: Int64
    private var localConnected = false
    private var localDownAt: Int64?
    private var callActive = false
    private var remoteAvailable = false
    private var remoteConnected = false
    private var lastTrafficAt: Int64 = 0

    public init(remoteAfterMs: Int64 = 10_000, remoteQuietMs: Int64 = 60_000) {
        self.remoteAfterMs = remoteAfterMs
        self.remoteQuietMs = remoteQuietMs
    }

    public var isLocalConnected: Bool { localConnected }
    public var isRemoteConnected: Bool { remoteConnected }
    public var isCallActive: Bool { callActive }

    public mutating func onLocal(up: Bool, nowMs: Int64) {
        if up == localConnected {
            // The first observation that there is no local link starts the grace.
            if !up && localDownAt == nil { localDownAt = nowMs }
            return
        }
        localConnected = up
        localDownAt = up ? nil : nowMs
    }

    public mutating func onRemoteAvailable(_ available: Bool) {
        remoteAvailable = available
        if !available { remoteConnected = false }
    }

    public mutating func onRemote(connected: Bool) {
        remoteConnected = connected
    }

    public mutating func onCall(_ active: Bool) {
        callActive = active
    }

    public mutating func onTraffic(nowMs: Int64) {
        if nowMs > lastTrafficAt { lastTrafficAt = nowMs }
    }

    /// The carrier that should carry traffic now.
    public func desired(nowMs: Int64) -> Carrier {
        if localConnected { return .local }
        if !remoteAvailable { return .none }
        guard let since = localDownAt else { return .none }
        return nowMs - since >= remoteAfterMs ? .remote : .none
    }

    /// True when a remote link that is up should now be closed because local is back and idle.
    public func shouldCloseRemote(nowMs: Int64) -> Bool {
        remoteConnected && localConnected && !callActive && nowMs - lastTrafficAt >= remoteQuietMs
    }
}

/// The remote room this iPhone paired with, stored with its identity (Keychain) when the link carried remote info.
public struct RemoteConfig: Codable, Equatable, Sendable {
    public var relay: String
    public var room: String
    public var secret: String
    public var expiresAtMs: Int64?

    public init(relay: String, room: String, secret: String, expiresAtMs: Int64? = nil) {
        self.relay = relay
        self.room = room
        self.secret = secret
        self.expiresAtMs = expiresAtMs
    }

    public var pairing: RemotePairing? {
        guard let relay = RemotePairing.normalizeRelay(relay), RemotePairing.validRoom(room),
              RemotePairing.validSecret(secret) else { return nil }
        return RemotePairing(relay: relay, room: room, secret: secret)
    }
}

/// One text event from the signaling server (protocol/REMOTE.md §3.2).
public enum RemoteEvent: Equatable, Sendable {
    case hello(role: String)
    case peer(state: String)
    case wake(pushed: Bool, reason: String?)
    case pong
    /// JSON the server relayed from the other peer (WebRTC signaling, extensions).
    case opaque(String)

    /// Nil when the text is not JSON at all (relayed opaque text).
    public static func parse(_ data: Data) -> RemoteEvent? {
        guard let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
        switch obj["t"] as? String {
        case "hello": return .hello(role: obj["role"] as? String ?? "")
        case "peer": return .peer(state: obj["state"] as? String ?? "")
        case "wake":
            let reason = obj["reason"] as? String
            return .wake(pushed: obj["pushed"] as? Bool ?? false, reason: reason?.isEmpty == true ? nil : reason)
        case "pong", "ping": return .pong
        default: return .opaque(String(decoding: data, as: UTF8.self))
        }
    }

    public static func parse(_ text: String) -> RemoteEvent? { parse(Data(text.utf8)) }
}

/// Small JSON contracts of the signaling HTTP API (protocol/REMOTE.md §2).
public enum RemoteHTTP {
    public static func registerBody(room: String, secret: String, gatewayName: String) -> Data? {
        try? JSONSerialization.data(withJSONObject: ["room": room, "secret": secret, "gatewayName": gatewayName], options: [.sortedKeys])
    }

    public static func joinBody(room: String, secret: String, role: String) -> Data? {
        try? JSONSerialization.data(withJSONObject: ["room": room, "secret": secret, "role": role], options: [.sortedKeys])
    }

    public static func secretBody(room: String, secret: String) -> Data? {
        try? JSONSerialization.data(withJSONObject: ["room": room, "secret": secret], options: [.sortedKeys])
    }

    public static func rotateBody(room: String, secret: String, newSecret: String) -> Data? {
        try? JSONSerialization.data(withJSONObject: ["room": room, "secret": secret, "newSecret": newSecret], options: [.sortedKeys])
    }

    public static func pushBody(room: String, secret: String, role: String, token: String) -> Data? {
        try? JSONSerialization.data(withJSONObject: ["room": room, "secret": secret, "role": role, "token": token], options: [.sortedKeys])
    }

    public static func parseJoin(_ data: Data) -> (ticket: String, roomExpiresAtMs: Int64?)? {
        guard let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let ticket = obj["ticket"] as? String, ticket.unicodeScalars.count == RemoteAuth.ticketLength else { return nil }
        let expiry = (obj["roomExpiresAtMs"] as? NSNumber)?.int64Value
        return (ticket, expiry)
    }

    /// Room expiry in Unix ms from a register, join, renew or rotate answer.
    public static func parseExpiresAt(_ data: Data) -> Int64? {
        guard let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
        for key in ["roomExpiresAtMs", "expiresAtMs"] {
            if let value = (obj[key] as? NSNumber)?.int64Value, value > 0 { return value }
        }
        return nil
    }

    /// The signaling WebSocket address for a relay origin (https → wss, http → ws; tests use http).
    public static func wsURL(relay: String, path: String = "/v1/ws") -> URL? {
        let trimmed = relay.trimmingCharacters(in: .whitespacesAndNewlines)
        let base: String
        if trimmed.lowercased().hasPrefix("https://") {
            base = "wss://" + String(trimmed.dropFirst("https://".count))
        } else if trimmed.lowercased().hasPrefix("http://") {
            base = "ws://" + String(trimmed.dropFirst("http://".count))
        } else {
            return nil
        }
        let trimmedBase = base.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        guard URL(string: trimmedBase) != nil else { return nil }
        return URL(string: trimmedBase + path)
    }

    /// The server's own error message in a failed answer, for the UI and the link log.
    public static func parseError(_ data: Data) -> String? {
        guard let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let message = obj["error"] as? String, !message.isEmpty else { return nil }
        return message
    }
}
