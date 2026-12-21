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

    func testRemoteLinkHelpersAndConfig() throws {
        let code = PairingCode(peripheralKey: Data([4] + [UInt8](repeating: 0, count: 64)),
                               token: Data(repeating: 1, count: 16), deviceName: "Phone")
        let link = code.link
        XCTAssertFalse(RemotePairing.hasRemoteItems(link))
        let remote = RemotePairing(relay: "https://bridge.example.com", room: "AAECAwQFBgcICQoLDA0ODw",
                                   secret: "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")
        let remoteLink = try XCTUnwrap(RemotePairing.withRemote(link, remote: remote))
        XCTAssertTrue(RemotePairing.hasRemoteItems(remoteLink))
        XCTAssertNotNil(RemotePairing.parse(remoteLink))
        XCTAssertTrue(RemotePairing.hasRemoteItems("tether1:abc?relay=x")) // remote items anywhere in the query fail safe
        XCTAssertEqual(RemoteHTTP.wsURL(relay: "https://bridge.example.com")?.absoluteString, "wss://bridge.example.com/v1/ws")
        XCTAssertEqual(RemoteHTTP.wsURL(relay: "http://127.0.0.1:8080/")?.absoluteString, "ws://127.0.0.1:8080/v1/ws")
        XCTAssertNil(RemoteHTTP.wsURL(relay: ""))

        let cfg = RemoteConfig(relay: "https://bridge.example.com", room: "AAECAwQFBgcICQoLDA0ODw",
                               secret: "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8", expiresAtMs: 42)
        let data = try JSONEncoder().encode(cfg)
        XCTAssertEqual(try JSONDecoder().decode(RemoteConfig.self, from: data), cfg)
        XCTAssertEqual(cfg.pairing?.relay, "https://bridge.example.com")
        let broken = RemoteConfig(relay: "http://bridge.example.com", room: "bad", secret: "x")
        XCTAssertNil(broken.pairing)
    }

    func testServerEventsAndHttpContracts() throws {
        XCTAssertEqual(RemoteEvent.parse("{\"t\":\"hello\",\"role\":\"client\"}"), .hello(role: "client"))
        XCTAssertEqual(RemoteEvent.parse("{\"t\":\"peer\",\"state\":\"joined\"}"), .peer(state: "joined"))
        XCTAssertEqual(RemoteEvent.parse("{\"t\":\"peer\",\"state\":\"left\"}"), .peer(state: "left"))
        XCTAssertEqual(RemoteEvent.parse("{\"t\":\"wake\",\"pushed\":true}"), .wake(pushed: true, reason: nil))
        XCTAssertEqual(RemoteEvent.parse("{\"t\":\"wake\",\"pushed\":false,\"reason\":\"client online\"}"),
                       .wake(pushed: false, reason: "client online"))
        XCTAssertEqual(RemoteEvent.parse("{\"t\":\"pong\"}"), .pong)
        XCTAssertNil(RemoteEvent.parse("not json"))
        XCTAssertEqual(RemoteEvent.parse("{\"t\":\"offer\"}"), .opaque("{\"t\":\"offer\"}"))

        let v = try vectors()
        let room = v["room"] as! String
        let secret = v["secret"] as! String
        let join = try XCTUnwrap(RemoteHTTP.joinBody(room: room, secret: secret, role: "gateway"))
        let joinObject = try XCTUnwrap(JSONSerialization.jsonObject(with: join) as? [String: Any])
        XCTAssertEqual(joinObject["role"] as? String, "gateway")
        XCTAssertEqual(joinObject["secret"] as? String, secret)
        let rotate = try XCTUnwrap(RemoteHTTP.rotateBody(room: room, secret: secret, newSecret: "new"))
        let rotateObject = try XCTUnwrap(JSONSerialization.jsonObject(with: rotate) as? [String: Any])
        XCTAssertEqual(rotateObject["newSecret"] as? String, "new")

        let ticket = String(repeating: "A", count: 43)
        let joinReply = try XCTUnwrap("{\"ticket\":\"\(ticket)\",\"expiresInMs\":60000,\"roomExpiresAtMs\":123}".data(using: .utf8))
        let parsedJoin = try XCTUnwrap(RemoteHTTP.parseJoin(joinReply))
        XCTAssertEqual(parsedJoin.ticket, ticket)
        XCTAssertEqual(parsedJoin.roomExpiresAtMs, 123)
        XCTAssertNil(RemoteHTTP.parseJoin(Data("{\"ticket\":\"short\"}".utf8)))
        XCTAssertNil(RemoteHTTP.parseJoin(Data("not json".utf8)))
        XCTAssertEqual(RemoteHTTP.parseExpiresAt(Data("{\"roomExpiresAtMs\":123}".utf8)), 123)
        XCTAssertEqual(RemoteHTTP.parseExpiresAt(Data("{\"expiresAtMs\":456}".utf8)), 456)
        XCTAssertNil(RemoteHTTP.parseExpiresAt(Data("{\"ok\":true}".utf8)))
        XCTAssertEqual(RemoteHTTP.parseError(Data("{\"error\":\"wrong room or secret\"}".utf8)), "wrong room or secret")
        XCTAssertNil(RemoteHTTP.parseError(Data("{}".utf8)))
    }

    func testRtcSignalRoundTripAndLimits() throws {
        let sdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
        let text = try XCTUnwrap(RtcSignal(kind: .offer, sdp: sdp).encode())
        let parsed = try XCTUnwrap(RtcSignal.parse(text))
        XCTAssertEqual(parsed.kind, .offer)
        XCTAssertEqual(parsed.sdp, sdp)
        XCTAssertTrue(text.contains("\"rtc\""))
        XCTAssertNil(RtcSignal(kind: .offer).encode())                        // no sdp
        XCTAssertNil(RtcSignal(kind: .ice, candidate: String(repeating: "x", count: RtcSignal.maxCandidate + 1)).encode())
        XCTAssertNil(RtcSignal.parse("{\"t\":\"rtc\",\"v\":1,\"kind\":\"use\",\"path\":\"carrier-pigeon\"}"))
        XCTAssertNotNil(RtcSignal.parse(try XCTUnwrap(RtcSignal(kind: .use, path: .dataChannel).encode())))
        XCTAssertEqual(RtcSignal.parse("{\"t\":\"rtc\",\"v\":1,\"kind\":\"use\",\"path\":\"ws\"}")?.path, .webSocket)

        // Foreign, versioned and oversized frames are refused: the server relays them verbatim.
        XCTAssertNil(RtcSignal.parse("{\"t\":\"rtc\",\"kind\":\"offer\",\"sdp\":\"x\"}"))
        XCTAssertNil(RtcSignal.parse("{\"t\":\"rtc\",\"v\":2,\"kind\":\"offer\",\"sdp\":\"x\"}"))
        XCTAssertNil(RtcSignal.parse("{\"t\":\"peer\",\"state\":\"joined\"}"))
        XCTAssertNil(RtcSignal.parse("not json"))
        // One character over the SDP limit, and a frame the server would refuse outright.
        XCTAssertNil(RtcSignal.parse("{\"t\":\"rtc\",\"v\":1,\"kind\":\"offer\",\"sdp\":\"" +
            String(repeating: "x", count: RtcSignal.maxSDP + 1) + "\"}"))
        XCTAssertNil(RtcSignal.parse("{\"t\":\"rtc\",\"v\":1,\"kind\":\"offer\",\"sdp\":\"" +
            String(repeating: "x", count: RtcSignal.maxText) + "\"}"))
    }

    func testRtcPathPolicyGatewayAndClient() {
        var gateway = RtcPathPolicy(role: .gateway, deadlineMs: 4_000)
        XCTAssertEqual(gateway.path(nowMs: 0), .webSocket)                    // no session at all
        gateway.onPeerJoined(nowMs: 1_000)
        XCTAssertEqual(gateway.path(nowMs: 2_000), .pending)
        XCTAssertNil(gateway.announcement(nowMs: 2_000))
        gateway.onDataChannelOpen(nowMs: 1_800)
        XCTAssertEqual(gateway.path(nowMs: 1_900), .dataChannel)
        XCTAssertEqual(gateway.announcement(nowMs: 1_900), .dataChannel)
        XCTAssertNil(gateway.announcement(nowMs: 2_000))                      // announced once

        var timeout = RtcPathPolicy(role: .gateway, deadlineMs: 4_000)
        timeout.onPeerJoined(nowMs: 0)
        XCTAssertEqual(timeout.path(nowMs: 3_999), .pending)
        XCTAssertEqual(timeout.announcement(nowMs: 4_000), .webSocket)

        var failed = RtcPathPolicy(role: .gateway, deadlineMs: 4_000)
        failed.onPeerJoined(nowMs: 0)
        failed.onDataChannelFailed(nowMs: 500)
        XCTAssertEqual(failed.path(nowMs: 600), .webSocket)
        XCTAssertEqual(failed.announcement(nowMs: 600), .webSocket)
        XCTAssertTrue(failed.dataChannelFailed)

        var client = RtcPathPolicy(role: .client, deadlineMs: 4_000)
        client.onPeerJoined(nowMs: 0)
        client.onDataChannelOpen(nowMs: 700)
        XCTAssertEqual(client.path(nowMs: 900), .pending)                     // waits for the gateway
        XCTAssertNil(client.announcement(nowMs: 900))                         // a client never announces
        client.onDecision(.dataChannel, nowMs: 1_000)
        XCTAssertEqual(client.path(nowMs: 1_000), .dataChannel)

        // No framework in this build (or no TURN credentials): the relay at once, no 4 s wait.
        var bare = RtcPathPolicy(role: .client, deadlineMs: 4_000)
        bare.onPeerJoined(nowMs: 0)
        bare.noCarrier()
        XCTAssertEqual(bare.path(nowMs: 10), .webSocket)
        XCTAssertTrue(bare.dataChannelFailed)

        var late = RtcPathPolicy(role: .client, deadlineMs: 4_000)
        late.onPeerJoined(nowMs: 0)
        XCTAssertEqual(late.path(nowMs: 4_000), .webSocket)
        late.onDecision(.dataChannel, nowMs: 4_100)                        // too late to move the session
        XCTAssertEqual(late.path(nowMs: 4_100), .webSocket)

        var again = RtcPathPolicy(role: .gateway, deadlineMs: 4_000)
        again.onPeerJoined(nowMs: 0)
        again.onDataChannelFailed(nowMs: 100)
        XCTAssertEqual(again.path(nowMs: 200), .webSocket)
        again.onPeerJoined(nowMs: 60_000)
        XCTAssertEqual(again.path(nowMs: 60_100), .pending)
        XCTAssertFalse(again.dataChannelFailed)
        again.reset()
        XCTAssertEqual(again.path(nowMs: 60_200), .webSocket)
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

        policy.onLocal(up: true, nowMs: 99_000)
        policy.onLocal(up: false, nowMs: 100_000)
        policy.onLocal(up: false, nowMs: 102_000)
        policy.onRemoteAvailable(true)
        XCTAssertEqual(policy.desired(nowMs: 109_999), .none)
        XCTAssertEqual(policy.desired(nowMs: 110_000), .remote)
    }
}
