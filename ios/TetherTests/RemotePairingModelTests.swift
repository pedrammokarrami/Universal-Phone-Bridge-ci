import XCTest
@testable import TetherCore
@testable import Tether

/// Remote pairing through the app: the room is stored with the identity, cleared by a local pairing or
/// unpairing, and a remote link opened from outside asks before pairing.
final class RemotePairingModelTests: XCTestCase {
    private let room = "AAECAwQFBgcICQoLDA0ODw"
    private let secret = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"

    private func code() -> PairingCode {
        PairingCode(peripheralKey: Data([4] + [UInt8](repeating: 0, count: 64)), token: Data(repeating: 1, count: 16), deviceName: "Phone")
    }

    @MainActor func testPairWithRemoteStoresTheRoomAndUnpairClearsIt() {
        let model = AppModel.shared
        model.resetForTests()
        let remote = RemotePairing(relay: "https://bridge.example.com", room: room, secret: secret)
        model.pair(code(), remote: remote)
        XCTAssertEqual(model.remoteConfig?.relay, "https://bridge.example.com")
        XCTAssertEqual(model.remoteConfig?.room, room)
        XCTAssertEqual(model.remoteConfig?.secret, secret)

        // Synced data is wiped by a new pairing, the room stays.
        let first = model.remoteConfig
        model.pair(code(), remote: remote)
        XCTAssertEqual(model.remoteConfig, first)

        model.unpair()
        XCTAssertNil(model.remoteConfig)
        settle()
        model.resetForTests()
    }

    @MainActor func testLocalPairingClearsRemoteConfig() {
        let model = AppModel.shared
        model.resetForTests()
        model.pair(code(), remote: RemotePairing(relay: "https://bridge.example.com", room: room, secret: secret))
        XCTAssertNotNil(model.remoteConfig)
        settle()
        model.resetForTests()
        XCTAssertNil(model.remoteConfig)
        model.pair(code())
        XCTAssertNil(model.remoteConfig)
        settle()
        model.resetForTests()
    }

    @MainActor func testRouterParsesTheRemoteLinkAndNeverPairsByItself() {
        let model = AppModel.shared
        model.resetForTests()
        Router.shared.pairRequest = nil
        let remote = RemotePairing(relay: "https://bridge.example.com", room: room, secret: secret)
        let link = RemotePairing.withRemote(code().link, remote: remote)!
        Router.shared.open(url: URL(string: link)!)
        let request = Router.shared.pairRequest
        XCTAssertEqual(request?.remote?.room, room)
        XCTAssertEqual(request?.remote?.relay, "https://bridge.example.com")
        XCTAssertEqual(request?.code.deviceName, "Phone")
        // Opening the link only asks; nothing is paired until the owner taps Pair.
        XCTAssertFalse(model.isPaired)
        XCTAssertNil(model.remoteConfig)

        // A broken remote item is reported, never silently treated as a local code.
        Router.shared.pairRequest = nil
        model.lastError = nil
        let broken = "\(code().link)&relay=http%3A%2F%2Fbridge.example.com&room=\(room)&secret=\(secret)"
        Router.shared.open(url: URL(string: broken)!)
        XCTAssertNil(Router.shared.pairRequest)
        XCTAssertNotNil(model.lastError)
        model.resetForTests()
    }

    private func settle(_ seconds: TimeInterval = 0.15) {
        let done = expectation(description: "link queue")
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds) { done.fulfill() }
        wait(for: [done], timeout: seconds + 2)
    }
}
