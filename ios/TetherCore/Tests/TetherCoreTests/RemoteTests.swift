import XCTest
@testable import TetherCore
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

final class RemoteTests: XCTestCase {
    private func vectors() throws -> [String: Any] {
        let url = Bundle.module.url(forResource: "remote-vectors", withExtension: "json")
        let data = try XCTUnwrap(url)
        let object = try JSONSerialization.jsonObject(with: Data(contentsOf: data))
        return try XCTUnwrap(object as? [String: Any])
    }

    func testRemotePairingLinkRoundTrip() throws {
        let v = try vectors()
        let room = v["room"] as! String
        let secret = v["secret"] as! String
        let remoteLink = v["remoteLink"] as! String
        let baseLink = v["pairLink"] as! String

        let parsed = try XCTUnwrap(RemotePairing.parse(remoteLink))
        XCTAssertEqual(parsed.relay, "https://bridge.example.com:8443")
        XCTAssertEqual(parsed.room, room)
        XCTAssertEqual(parsed.secret, secret)
        XCTAssertTrue(RemotePairing.validRoom(room))
        XCTAssertTrue(RemotePairing.validSecret(secret))

        // The existing Tether reader still accepts the extended link and ignores the extra items.
        let extended = try XCTUnwrap(PairingCode.parse(remoteLink))
        let base = try XCTUnwrap(PairingCode.parse(baseLink))
        XCTAssertEqual(base.peripheralKey, extended.peripheralKey)
        XCTAssertEqual(base.token, extended.token)
        XCTAssertEqual(base.deviceName, extended.deviceName)

        XCTAssertEqual(RemotePairing.withRemote(baseLink, remote: parsed), remoteLink)
        XCTAssertNil(RemotePairing.withRemote(remoteLink, remote: parsed))
        XCTAssertNil(RemotePairing.parse(baseLink))
        XCTAssertNil(RemotePairing.withRemote("tether1:abc", remote: parsed))
        XCTAssertNil(RemotePairing.parse("tether1:\(baseLink)"))
    }

    func testRelayUrlRulesAndEncoding() throws {
        let v = try vectors()
        let relay = v["relay"] as! String
        let relayWithPort = v["relayWithPort"] as! String
        XCTAssertEqual(RemotePairing.normalizeRelay(relay), relay)
        XCTAssertEqual(RemotePairing.normalizeRelay("\(relay)/"), relay)
        XCTAssertEqual(RemotePairing.normalizeRelay("  HTTPS://BRIDGE.EXAMPLE.COM/  "), relay)
        XCTAssertEqual(RemotePairing.normalizeRelay(relayWithPort), relayWithPort)
        XCTAssertEqual(RemotePairing.normalizeRelay("\(relayWithPort)/"), relayWithPort)
        XCTAssertNil(RemotePairing.normalizeRelay(""))
        XCTAssertNil(RemotePairing.normalizeRelay("https://" + String(repeating: "a", count: 300) + ".com"))

        for invalid in v["invalidRelays"] as! [String] {
            XCTAssertNil(RemotePairing.normalizeRelay(invalid), "relay accepted: \(invalid)")
        }

        let encoded = v["relayEncoded"] as! String
        XCTAssertEqual(RemotePairing.percentEncode(relayWithPort), encoded)
        XCTAssertEqual(RemotePairing.percentDecode(encoded), relayWithPort)
        XCTAssertEqual(RemotePairing.percentDecode(RemotePairing.percentEncode("AZaz09-._~")), "AZaz09-._~")
        XCTAssertEqual(RemotePairing.percentDecode("a+b"), "a+b")
        let persian = "\u{0641}\u{0627}\u{0631}\u{0633}\u{06CC}"
        XCTAssertEqual(RemotePairing.percentDecode(RemotePairing.percentEncode(persian)), persian)
        XCTAssertNil(RemotePairing.percentDecode("bad%2"))
        XCTAssertNil(RemotePairing.percentDecode("bad%ZZ"))
        XCTAssertNil(RemotePairing.percentDecode("%C3%28"))
    }

    func testRoomSecretAndPushValidation() throws {
        let v = try vectors()
        let room = v["room"] as! String
        let secret = v["secret"] as! String
        for invalid in v["invalidRooms"] as! [String] {
            XCTAssertFalse(RemotePairing.validRoom(invalid), "room accepted: \(invalid)")
        }
        for invalid in v["invalidSecrets"] as! [String] {
            XCTAssertFalse(RemotePairing.validSecret(invalid), "secret accepted: \(invalid)")
        }

        let push = v["pushToken"] as! String
        XCTAssertTrue(RemoteAuth.validPushToken(push))
        XCTAssertTrue(RemoteAuth.validPushToken(push.uppercased()))
        for invalid in v["invalidPushTokens"] as! [String] {
            XCTAssertFalse(RemoteAuth.validPushToken(invalid), "push token accepted: \(invalid)")
        }

        // The server stores SHA-256 of the decoded 32 secret bytes.
        let hash = try XCTUnwrap(RemoteAuth.secretHash(secret))
        XCTAssertEqual(hash.count, 32)
        XCTAssertEqual(hash.hex, v["secretHashHex"] as? String)
        XCTAssertEqual(RemoteAuth.secretHashHex(secret), v["secretHashHex"] as? String)
        XCTAssertNil(RemoteAuth.secretHash("short"))
        XCTAssertNil(RemoteAuth.secretHashHex(room))

        // The parsed link keeps the same secret and hash.
        let parsed = try XCTUnwrap(RemotePairing.parse(v["remoteLink"] as! String))
        let raw = try XCTUnwrap(Data(base64URL: parsed.secret))
        XCTAssertEqual(Data(SHA256.hash(data: raw)).hex, v["secretHashHex"] as? String)
    }

    func testParseRejectsBrokenExtraItems() throws {
        let v = try vectors()
        let base = v["pairLink"] as! String
        let room = v["room"] as! String
        let secret = v["secret"] as! String
        let relay = "https%3A%2F%2Fbridge.example.com"

        XCTAssertNil(RemotePairing.parse("\(base)&relay=\(relay)&room=\(room)"))
        XCTAssertNil(RemotePairing.parse("\(base)&relay=\(relay)&secret=\(secret)"))
        XCTAssertNil(RemotePairing.parse("\(base)&room=\(room)&secret=\(secret)"))
        XCTAssertNil(RemotePairing.parse("\(base)&relay=\(relay)&room=bad&secret=\(secret)"))
        XCTAssertNil(RemotePairing.parse("\(base)&relay=\(relay)&room=\(room)&secret=bad"))
        XCTAssertNil(RemotePairing.parse("\(base)&relay=http%3A%2F%2Fbridge.example.com&room=\(room)&secret=\(secret)"))
        XCTAssertNil(RemotePairing.parse("\(base)&relay=\(relay)&relay=\(relay)&room=\(room)&secret=\(secret)"))
        XCTAssertNil(RemotePairing.parse("\(base)&relay=%ZZ&room=\(room)&secret=\(secret)"))
        XCTAssertNotNil(RemotePairing.parse("\(base)&x=1&relay=\(relay)&room=\(room)&secret=\(secret)"))
    }

    func testLocalFirstRemoteAfterTenSecondsAndQuietClose() {
        var policy = TransportPolicy()
        XCTAssertEqual(policy.desired(nowMs: 0), .none)
        policy.onLocal(up: false, nowMs: 1_000)
        policy.onRemoteAvailable(true)
        XCTAssertEqual(policy.desired(nowMs: 10_999), .none)
        XCTAssertEqual(policy.desired(nowMs: 11_000), .remote)

        policy.onLocal(up: true, nowMs: 12_000)
        policy.onRemote(connected: true)
        policy.onTraffic(nowMs: 12_000)
        XCTAssertEqual(policy.desired(nowMs: 12_000), .local)
        XCTAssertFalse(policy.shouldCloseRemote(nowMs: 71_999))
        XCTAssertTrue(policy.shouldCloseRemote(nowMs: 72_000))
        XCTAssertTrue(policy.isLocalConnected)
        XCTAssertTrue(policy.isRemoteConnected)

        policy.onLocal(up: false, nowMs: 80_000)
        XCTAssertFalse(policy.shouldCloseRemote(nowMs: 200_000))
        XCTAssertEqual(policy.desired(nowMs: 80_001), .none)
        XCTAssertEqual(policy.desired(nowMs: 90_000), .remote)
    }

    func testActiveCallKeepsItsTransport() {
        var policy = TransportPolicy()
        policy.onLocal(up: false, nowMs: 0)
        policy.onRemoteAvailable(true)
        policy.onRemote(connected: true)
        policy.onTraffic(nowMs: 0)
        policy.onCall(true)
        XCTAssertEqual(policy.desired(nowMs: 10_000), .remote)

        policy.onLocal(up: true, nowMs: 20_000)
        policy.onTraffic(nowMs: 20_000)
        XCTAssertEqual(policy.desired(nowMs: 20_000), .local)
        XCTAssertFalse(policy.shouldCloseRemote(nowMs: 200_000))
        policy.onCall(false)
        policy.onTraffic(nowMs: 200_000)
        XCTAssertFalse(policy.shouldCloseRemote(nowMs: 259_999))
        XCTAssertTrue(policy.shouldCloseRemote(nowMs: 260_000))
    }

    func testUnavailableRemoteAndRepeatedEvents() {
        var policy = TransportPolicy()
        policy.onLocal(up: false, nowMs: 0)
        policy.onRemoteAvailable(false)
        XCTAssertEqual(policy.desired(nowMs: 30_000), .none)
        policy.onRemoteAvailable(true)
        XCTAssertEqual(policy.desired(nowMs: 30_000), .remote)
        policy.onRemote(connected: true)
        policy.onRemoteAvailable(false)
        XCTAssertFalse(policy.isRemoteConnected)
        XCTAssertEqual(policy.desired(nowMs: 30_000), .none)

        policy.onLocal(up: false, nowMs: 100_000)
        policy.onLocal(up: false, nowMs: 102_000)
        policy.onRemoteAvailable(true)
        XCTAssertEqual(policy.desired(nowMs: 109_999), .none)
        XCTAssertEqual(policy.desired(nowMs: 110_000), .remote)
    }
}
