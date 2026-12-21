// The CoreBluetooth central exists on Apple platforms only; everything else in TetherCore builds everywhere.
#if canImport(CoreBluetooth)
import CoreBluetooth
import CryptoKit
import Foundation
import Network

public enum TetherUUID {
    public static let service = CBUUID(string: "5ABF5C3C-2BF1-4B1C-9E8E-5D153F835BD5")
    public static let psm = CBUUID(string: "6C0D1EB1-67F4-4181-9752-9CC90D6EFF88")
    public static let rx = CBUUID(string: "214E1CD9-F397-4A0F-BB6C-ED1D8C7A38A5")
    public static let tx = CBUUID(string: "7BA52139-0888-4234-A49D-0271E0F2A647")
    public static let wake = CBUUID(string: "9A3F1C52-7E0B-4D8A-B1E6-2C5D4F7A8E31")
}

/// Where the link keeps its long-term state (Keychain on iOS, a file for the Mac test tool).
public protocol IdentityStore: AnyObject {
    /// Our static P-256 private key (raw 32 bytes), created on first use.
    func staticKey() -> P256.KeyAgreement.PrivateKey
    var peerKey: Data? { get set }
    var peerName: String? { get set }
    var peripheralID: UUID? { get set }
}

/// Stores the remote room with the identity (the app's Keychain store); stores without it stay local-only.
public protocol RemoteConfigStore: AnyObject {
    var remoteConfig: RemoteConfig? { get set }
}

public protocol TetherLinkDelegate: AnyObject {
    func link(_ link: TetherLink, didChange state: TetherLink.State)
    func link(_ link: TetherLink, didReceive header: MessageHeader, data: Data)
    func link(_ link: TetherLink, didReceiveAudio frame: AudioFrame)
    func link(_ link: TetherLink, didFail reason: String)
}

/// BLE central side of the Tether link: discovery, L2CAP (or GATT fallback), handshake, sealed records,
/// keepalive and endless reconnect. All work happens on `queue`; delegate calls arrive on `queue`.
public final class TetherLink: NSObject {
    public enum State: Equatable, Sendable {
        case poweredOff, unauthorized, unpaired, searching, connecting, handshaking
        case connected(transport: String)

        public var isConnected: Bool { if case .connected = self { return true } else { return false } }
    }

    public weak var delegate: TetherLinkDelegate?
    public let queue: DispatchQueue
    public private(set) var state: State = .unpaired { didSet { if state != oldValue { delegate?.link(self, didChange: state) } } }
    public var log: (String) -> Void = { print("[link] \($0)") }

    private let store: IdentityStore
    private var central: CBCentralManager!
    private var peripheral: CBPeripheral?
    private var pairing: PairingCode?
    /// Other Tether phones nearby that rejected this iPhone: ignored for a while ([ForeignPeripherals], #88).
    private var foreign = ForeignPeripherals()
    /// The characteristics are looked up again for a session kept across a services change (no new setup).
    private var refreshingCharacteristics = false
    /// Rejects seen in the current pairing attempt, and the timer that reports an expired code if no other phone
    /// takes the pairing after the first one refused.
    private var pairingRejects = 0
    private var pairingRejectTimer: DispatchWorkItem?
    private var channel: CBL2CAPChannel?
    private var rxChar: CBCharacteristic?
    private var txChar: CBCharacteristic?
    private var transport = "none"
    private var reader = RecordReader()
    private var outBuffer = Data()
    private var handshake: CentralHandshake?
    private var session: SecureSession?
    /// When bytes last arrived from the Android phone (a wake checks that the session still answers).
    private var lastReceivedAt = Date.distantPast
    private var keys: SessionKeys?
    /// Request ids, taken from any thread without waiting for the link queue (`send` is called from the main thread,
    /// and a `queue.sync` there waited behind whatever the link queue was doing, e.g. a big sync page).
    private let ids = RequestIds()
    private var keepalive: DispatchSourceTimer?
    private var l2capTimer: DispatchWorkItem?
    /// L2CAP open failed on this connection and the session runs over GATT: [L2capUpgrade] tries L2CAP again.
    private var l2capOpenFailed = false
    private var upgradeTries = 0
    private var upgradeItem: DispatchWorkItem?
    /// A call is up (ringing, dialing, active or held): the session is not restarted to try L2CAP again meanwhile.
    private var callsUp = false
    /// Remote mode (protocol/REMOTE.md): the room, its WebSocket, the local-first policy and reconnect state.
    private var remoteConfig: RemoteConfig?
    private var remoteSocket: URLSessionWebSocketTask?
    private var remoteURLSession: URLSession?
    private var remoteSocketOpen = false
    private var remoteConnecting = false
    private var remotePeerReady = false
    private var remoteAttempts = 0
    private var remoteRetryItem: DispatchWorkItem?
    private var remoteWatchdog: DispatchWorkItem?
    private var remoteTicker: DispatchSourceTimer?
    private var remotePathMonitor: NWPathMonitor?
    private var remotePolicy = TransportPolicy()
    /// Why remote last stopped or failed, for the Link screen (no content, only the connection state).
    public private(set) var remoteStatus: String = "off"
    /// The carrier this session's records use: `webrtc`, `ws`, `none` between sessions.
    public private(set) var remotePathName: String = "none"
    /// The WebRTC carrier, when the app provides one (protocol/REMOTE.md §6); nil keeps the relay.
    public var remoteCarrierFactory: (() -> RemoteDataCarrier?)?
    private var remoteCarrier: RemoteDataCarrier?
    private var remotePathPolicy = RtcPathPolicy(role: .client)
    private var remotePath: RtcPathPolicy.Path = .pending
    private var remotePathDeadline: DispatchWorkItem?
    /// Records that arrived on the data channel before the session was delivered on it.
    private var earlyCarrier: [Data] = []
    /// The app tells the link whether any call is up (after every call change), so it never restarts the session to
    /// try L2CAP again during a call.
    public func setCallsUp(_ up: Bool) { queue.async {
        self.callsUp = up
        self.remotePolicy.onCall(up)
        if !up { self.remoteTick(); self.startIfReady() }
    } }
    private var audioBacklog = 0
    /// Round trip of the last keep-alive ping over the link, in ms (nil until one came back).
    public private(set) var lastRoundTripMs: Int?
    /// Measures the round trip now (call start), without waiting for the 25 s keep-alive.
    public func measureRoundTrip() { queue.async { if self.session != nil { self.sendNow(MsgType.ping, PingBody(ts: Int64(Date().timeIntervalSince1970 * 1000))) } } }

    /// - Parameters:
    ///   - store: Where the link keeps its identity and the paired phone.
    ///   - restoreID: CoreBluetooth state-restoration identifier (iOS background relaunch).
    ///   - queue: The queue all link work and every delegate call runs on.
    public init(store: IdentityStore, restoreID: String? = nil, queue: DispatchQueue = DispatchQueue(label: "tether.link")) {
        self.store = store
        self.queue = queue
        super.init()
        var opts: [String: Any] = [CBCentralManagerOptionShowPowerAlertKey: true]
        #if os(iOS)
        if let restoreID { opts[CBCentralManagerOptionRestoreIdentifierKey] = restoreID }
        #endif
        remoteConfig = (store as? RemoteConfigStore)?.remoteConfig
        central = CBCentralManager(delegate: self, queue: queue, options: opts)
        startRemoteTicker()
        startRemotePathMonitor()
    }

    public var isPaired: Bool { store.peerKey != nil }

    // MARK: - Public API (any thread)

    public func pair(with code: PairingCode) { pair(with: code, remote: nil) }

    /**
     * Pairs with the phone. With [remote], the same link also carries the remote room (protocol/REMOTE.md):
     * it is stored with the identity (Keychain) and the remote link starts at once when the QR was scanned
     * away from Bluetooth. A local pairing (no remote) clears any earlier remote room.
     */
    public func pair(with code: PairingCode, remote: RemotePairing?) {
        queue.async {
            if let remote, let relay = RemotePairing.normalizeRelay(remote.relay),
               RemotePairing.validRoom(remote.room), RemotePairing.validSecret(remote.secret) {
                let cfg = RemoteConfig(relay: relay, room: remote.room, secret: remote.secret)
                (self.store as? RemoteConfigStore)?.remoteConfig = cfg
                self.remoteConfig = cfg
            } else {
                (self.store as? RemoteConfigStore)?.remoteConfig = nil
                self.remoteConfig = nil
                self.stopRemote(reason: "local pairing", keepConfig: false)
            }
            self.log("pairing with \(code.deviceName)")
            self.pairing = code
            self.foreign.clear()
            self.pairingRejects = 0
            self.pairingRejectTimer?.cancel(); self.pairingRejectTimer = nil
            self.store.peerKey = code.peripheralKey
            self.store.peerName = code.deviceName
            self.store.peripheralID = nil
            self.disconnect(reason: "pairing")
            self.remotePolicy = TransportPolicy()
            self.remotePolicy.onLocal(up: false, nowMs: self.nowMs())
            self.remoteAttempts = 0
            self.startIfReady()
            if self.remoteConfig != nil {
                self.stopRemote(reason: "new remote pairing", keepConfig: true)
                self.startRemote(reason: "remote pairing")
            }
        }
    }

    public func unpair() {
        queue.async {
            if self.state.isConnected { self.sendNow(MsgType.unpair, Empty()) }
            self.queue.asyncAfter(deadline: .now() + 0.3) {
                (self.store as? RemoteConfigStore)?.remoteConfig = nil
                self.remoteConfig = nil
                self.stopRemote(reason: "unpaired", keepConfig: false)
                self.store.peerKey = nil
                self.store.peerName = nil
                self.store.peripheralID = nil
                self.pairing = nil
                self.disconnect(reason: "unpaired")
                self.central.stopScan()
                self.state = .unpaired
            }
        }
    }

    /// Sends a control message; returns the request id (use it to match `re` in replies). `re`: this answers the
    /// Android phone's request with that id (extensions, protocol §7).
    @discardableResult
    public func send<B: Encodable>(_ type: String, _ body: B, expectReply: Bool = false, re: Int? = nil) -> Int {
        let id = ids.next()
        queue.async { self.sendNow(type, body, id: expectReply ? id : nil, re: re) }
        return id
    }

    public func sendAudio(_ frame: AudioFrame) {
        queue.async {
            guard self.state.isConnected, let session = self.session else { return }
            // Drop-late: if the transport is backed up by more than ~100 ms of audio, skip this frame.
            if self.outBuffer.count > 4096 || self.audioBacklog > 5 { return }
            guard let r = try? session.seal(channel: Proto.channelAudio, frame.encoded()) else { return }
            self.write(r.encoded())
        }
    }

    // MARK: - Internals

    private func sendNow<B: Encodable>(_ type: String, _ body: B, id: Int? = nil, re: Int? = nil) {
        guard state.isConnected, let session else { return }
        do {
            let data = try Control.encode(type, body, id: id, re: re)
            // A record body holds at most 65534 bytes (seal adds 16): refuse instead of crashing in encoded().
            guard data.count <= 65_000 else { log("send \(type) refused: \(data.count) bytes is over the record limit"); return }
            write(try session.seal(channel: Proto.channelControl, data).encoded())
        } catch {
            log("send \(type) failed: \(error)")
        }
    }

    private static func phase(_ p: CBPeripheral?) -> LinkStart.Phase {
        guard let p else { return .none }
        switch p.state {
        case .connecting: return .connecting
        case .connected: return .connected
        case .disconnecting: return .disconnecting
        default: return .disconnected
        }
    }

    private func startIfReady() {
        // A remote session never blocks trying Bluetooth: local is preferred and replaces remote when it connects.
        // During a remote call Bluetooth is left for after the call (the call's transport never changes).
        if transport == "remote" {
            if callsUp { return }
            if session != nil || handshake != nil {
                if session != nil, peripheral == nil {
                    central.scanForPeripherals(withServices: [TetherUUID.service], options: nil)
                }
                return
            }
        }
        let busy = settingUp || channel != nil ||
            ((session != nil || handshake != nil || transport != "none") && transport != "remote")
        switch LinkStart.step(poweredOn: central.state == .poweredOn, paired: isPaired, held: Self.phase(peripheral), sessionOrSetup: busy) {
        case .notReady, .waitForConnect, .keep: return
        case .unpaired: state = .unpaired; return
        case .resume:
            // Restored by iOS (relaunch after suspension/termination) still connected, but our L2CAP
            // channel and session died with the old process: set them up again.
            if let p = peripheral {
                settingUp = true
                log("resuming restored connection")
                state = .connecting
                p.delegate = self
                armSetupWatchdog()
                p.discoverServices([TetherUUID.service])
            }
            return
        case .connect: break
        }
        if let id = store.peripheralID, let p = central.retrievePeripherals(withIdentifiers: [id]).first {
            log("pending connect to known peripheral \(id)")
            connect(p)
        }
        // Scan as well: the identifier changes until bonding, and after a reset of the Android phone's Bluetooth.
        if peripheral == nil || pairing != nil {
            state = .searching
        }
        central.scanForPeripherals(withServices: [TetherUUID.service], options: nil)
    }

    /// The app came to the foreground. Without a session, start over: a pending connect iOS has not completed (for
    /// example issued while the Android phone held its own LE link) is cancelled and issued again, with a scan, and
    /// the back-off from earlier failures is forgotten: opening the app must link within seconds.
    public func appBecameActive() {
        connectAfresh("app active without a session: connecting afresh")
        queue.async {
            if self.isPaired, self.transport != "remote", self.remoteConfig != nil {
                self.remoteTick()
                // Opening the app away from the phone should not wait for a long back-off: reconnect now.
                if self.session == nil && self.remoteSocket == nil && !self.remoteConnecting &&
                    !self.localLinkPresent() && self.remotePolicy.desired(nowMs: self.nowMs()) == .remote {
                    self.startRemote(reason: "app active")
                }
            }
        }
    }

    /** A PushKit VoIP push woke the app for a room: connect (or ping) the remote link now. */
    public func wakeFromRemotePush(room: String) {
        queue.async {
            guard self.remoteConfig?.room == room, self.isPaired else { return }
            if self.transport == "remote", self.session != nil {
                self.sendNow(MsgType.ping, PingBody(ts: self.nowMs()))
                return
            }
            self.remotePolicy.onLocal(up: self.localLinkPresent(), nowMs: self.nowMs())
            self.startRemote(reason: "PushKit wake")
        }
    }

    private func connectAfresh(_ why: String) {
        queue.async {
            guard self.isPaired, self.session == nil, !self.settingUp else { return }
            self.log(why)
            self.failures.removeAll(); self.retryItem?.cancel(); self.retryItem = nil
            self.renewPendingConnect()
            self.startIfReady()
        }
    }

    /// A connect still pending after 10 s while the app runs is renewed (the timer does not run while suspended).
    private var connectWatchdog: DispatchWorkItem?

    /// didConnect came for the current connect (a nil-error disconnect before it is our own cancellation).
    private var connectedThisAttempt = false

    /// Cancels a pending connect and forgets its peripheral at once (LinkStart.renew): CoreBluetooth may report it as
    /// connecting for a while after the cancel, and a held one made startIfReady wait for a connect that never came.
    /// Its late disconnect (no error, never connected) is recognised as our own cancellation.
    private func renewPendingConnect() {
        let r = LinkStart.renew(Self.phase(peripheral))
        if r.cancel, let p = peripheral { central.cancelPeripheralConnection(p) }
        if r.forget { peripheral = nil; connectedThisAttempt = false }
    }

    private func connect(_ p: CBPeripheral) {
        peripheral = p
        p.delegate = self
        state = .connecting
        if p.state != .connected { connectedThisAttempt = false }
        connectWatchdog?.cancel()
        let w = DispatchWorkItem { [weak self] in
            guard let self, let cur = self.peripheral, cur.state == .connecting, !self.settingUp, self.session == nil else { return }
            self.log("connect still pending after 10 s: renewing")
            self.renewPendingConnect()
            self.startIfReady()
        }
        connectWatchdog = w
        queue.asyncAfter(deadline: .now() + 10, execute: w)
        // Never times out: iOS keeps it pending until the Android phone is in range, also while we are suspended.
        // No CBConnectPeripheralOptionEnableAutoReconnect: without the isReconnecting delegate variant iOS
        // rejects the connect with "One or more parameters were invalid". Our own retry re-issues connect().
        central.connect(p, options: [CBConnectPeripheralOptionNotifyOnDisconnectionKey: false])
    }

    private func disconnect(reason: String) {
        resetSession(reason: reason)
        log("disconnect: \(reason)")
        if let p = peripheral {
            if p.state == .connected { cancelledByUs = p.identifier }   // a connected link reports its end
            central.cancelPeripheralConnection(p)
        }
        peripheral = nil
    }

    /// Ends the session (channel, keys, buffers, timers) but not the Bluetooth connection.
    private func resetSession(reason: String) {
        // Link statistics: every session's transport, length and end reason (Link › Link log).
        if let since = sessionSince {
            log("session over \(transport) ended after \(Int(Date().timeIntervalSince(since))) s: \(reason)")
            sessionSince = nil
        }
        partialSince = nil
        refreshingCharacteristics = false
        keepalive?.cancel(); keepalive = nil
        setupWatchdog?.cancel(); setupWatchdog = nil
        l2capTimer?.cancel(); l2capTimer = nil
        upgradeItem?.cancel(); upgradeItem = nil
        if let ch = channel {
            let i: InputStream? = ch.inputStream, o: OutputStream? = ch.outputStream
            i?.close(); o?.close()
        }
        channel = nil
        session = nil
        handshake = nil
        keys = nil
        reader = RecordReader()
        outBuffer = Data()
        audioBacklog = 0
        transport = "none"
        settingUp = false
    }

    /// Sessions restarted in a row on a connection that stayed up (reset when a session comes up).
    private var restartsOnOpenConnection = 0

    private func failAndRetry(_ reason: String) {
        delegate?.link(self, didFail: reason)
        // A remote session needs a fresh WebSocket (and the gateway a fresh Transport on its side): the
        // same stream cannot carry a second Tether handshake once the first one failed.
        if transport == "remote" {
            resetSession(reason: reason)
            closeRemoteSocket()
            remotePolicy.onRemote(connected: false)
            remoteStatus = "reconnecting"
            state = isPaired ? .searching : .unpaired
            scheduleRemoteReconnect(reason)
            return
        }
        // The session ended but the Bluetooth connection is still up (the Android phone closed the channel, a stalled
        // stream, a protocol error): start a new session on it. Cancelling and connecting again does not work then:
        // iOS does not complete a new connect while an LE link to the Android phone still exists, and that link
        // stays up for tens of seconds (seen 2026-11-22: relinks of 15 s to over a minute). Twice in a row at most.
        if let p = peripheral, p.state == .connected, restartsOnOpenConnection < 2, pairing == nil,
           !reason.hasPrefix("setup timed out"), central.state == .poweredOn {
            restartsOnOpenConnection += 1
            resetSession(reason: reason)
            log("restarting the session on the open connection (\(reason))")
            settingUp = true
            state = .connecting
            p.delegate = self
            armSetupWatchdog()
            p.discoverServices([TetherUUID.service])
            return
        }
        restartsOnOpenConnection = 0
        disconnect(reason: reason)
        reconnectSoon()
    }

    /// Over GATT after a failed L2CAP open: restart the session on this connection later to try L2CAP again, never during
    /// a call ([setCallsUp]); a busy moment waits for the next round without using up a try.
    private func scheduleL2capUpgrade() {
        guard let delay = L2capUpgrade.delay(afterTries: upgradeTries) else { return }
        upgradeItem?.cancel()
        let item = DispatchWorkItem { [weak self] in
            guard let self, self.transport == "gatt", self.session != nil, let p = self.peripheral, p.state == .connected else { return }
            guard !self.callsUp else { self.scheduleL2capUpgrade(); return }
            self.upgradeTries += 1
            let reason = "trying L2CAP again (this connection fell back to GATT after a failed L2CAP open; try \(self.upgradeTries))"
            self.resetSession(reason: reason)
            self.log("restarting the session on the open connection (\(reason))")
            self.settingUp = true
            self.state = .connecting
            p.delegate = self
            self.armSetupWatchdog()
            p.discoverServices([TetherUUID.service])
        }
        upgradeItem = item
        queue.asyncAfter(deadline: .now() + delay, execute: item)
    }

    /// Recent failures, to back off when setup keeps failing instead of looping.
    private var failures: [Date] = []

    /// Re-issues the pending connect right away: a pending connect is the only thing that still works while
    /// iOS keeps the app suspended (timers do not run then, so a timer-only retry could wait minutes for the
    /// next wake-up). After repeated failures a short timer adds a pause before the next attempt.
    private func reconnectSoon() {
        let now = Date()
        let step = ReconnectPolicy.next(failures: failures, now: now)
        failures = step.failures
        if case .atOnce = step.action {
            if let id = store.peripheralID, central.state == .poweredOn, isPaired,
               let p = central.retrievePeripherals(withIdentifiers: [id]).first {
                log("reconnecting at once")
                connect(p)
            }
            scheduleRetry(after: 1)   // also scans, in case the Android phone's identifier changed
        } else {
            // Backing off: no pending connect, but a scan, which iOS keeps running while we are suspended and
            // which wakes us when the Android phone advertises (a timer alone would not run until the app is opened).
            if central.state == .poweredOn, isPaired { central.scanForPeripherals(withServices: [TetherUUID.service], options: nil) }
            if case .backOff(let seconds) = step.action { scheduleRetry(after: seconds) }
        }
    }

    /// Setup (services → PSM → L2CAP → handshake) normally takes well under a second. If it stalls (seen when
    /// the iPhone reconnects while the Android phone still holds the old, dead link), drop it and start over instead of
    /// waiting for iOS's 30 s ATT timeout.
    private var setupWatchdog: DispatchWorkItem?
    private func armSetupWatchdog() {
        setupWatchdog?.cancel()
        let item = DispatchWorkItem { [weak self] in
            guard let self, !self.state.isConnected, self.peripheral?.state == .connected else { return }
            self.failAndRetry("setup timed out")
        }
        setupWatchdog = item
        queue.asyncAfter(deadline: .now() + 12, execute: item)
    }

    /// A pairing attempt the phones refused: stop it and say so.
    private func pairingExpired() {
        pairingRejectTimer?.cancel(); pairingRejectTimer = nil
        delegate?.link(self, didFail: "Pairing code expired. Show a new one on the Android phone.")
        pairing = nil
        store.peerKey = nil
        stopRemote(reason: "pairing rejected", keepConfig: true)
        disconnect(reason: "pairing rejected")
        central.stopScan()
        state = .unpaired
    }

    /// After the first phone refused a pairing (perhaps another Tether phone, #88): if no phone takes the code within
    /// 15 s, the code itself was refused.
    private func armPairingRejectTimer() {
        guard pairingRejectTimer == nil else { return }
        let item = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.pairingRejectTimer = nil
            guard self.pairing != nil, self.session == nil, !self.settingUp else { return }
            self.log("no other phone took the pairing code")
            self.pairingExpired()
        }
        pairingRejectTimer = item
        queue.asyncAfter(deadline: .now() + 15, execute: item)
    }

    /// Exactly one pending retry at a time (stream end + disconnect + errors used to stack several).
    private var retryItem: DispatchWorkItem?
    private func scheduleRetry(after seconds: Double) {
        retryItem?.cancel()
        let item = DispatchWorkItem { [weak self] in self?.retryItem = nil; self?.startIfReady() }
        retryItem = item
        queue.asyncAfter(deadline: .now() + seconds, execute: item)
    }

    /// True from didConnect until the session is up or torn down: blocks a second, overlapping setup.
    private var settingUp = false
    /// Identifier of the peripheral whose connection we cancelled ourselves (its didDisconnect is expected).
    private var cancelledByUs: UUID?

    // MARK: transport

    private func openTransport(_ name: String) {
        transport = name
        reader = RecordReader()
        guard let peerKey = store.peerKey else { failAndRetry("no peer key"); return }
        let hs = CentralHandshake(staticKey: store.staticKey(), peerStatic: peerKey, token: pairing?.token)
        handshake = hs
        state = .handshaking
        write(hs.hello().encoded())
    }

    private func write(_ bytes: Data) {
        outBuffer.append(bytes)
        flush()
    }

    private func flush() {
        if transport == "remote" {
            flushRemote()
            return
        }
        if let ch = channel {
            let maybeOut: OutputStream? = ch.outputStream
            guard let out = maybeOut else { return }
            while !outBuffer.isEmpty && out.hasSpaceAvailable {
                let n = outBuffer.withUnsafeBytes { out.write($0.bindMemory(to: UInt8.self).baseAddress!, maxLength: min($0.count, 2048)) }
                if n <= 0 { break }
                outBuffer.removeFirst(n)
            }
        } else if let p = peripheral, let rx = rxChar {
            let chunk = max(20, p.maximumWriteValueLength(for: .withoutResponse))
            while !outBuffer.isEmpty && p.canSendWriteWithoutResponse {
                let n = min(chunk, outBuffer.count)
                p.writeValue(outBuffer.prefix(n), for: rx, type: .withoutResponse)
                outBuffer.removeFirst(n)
            }
        }
        audioBacklog = outBuffer.count / 80
    }

    private func received(_ data: Data) {
        lastReceivedAt = Date()
        if transport == "remote" { remotePolicy.onTraffic(nowMs: nowMs()) }
        reader.append(data)
        do {
            while let r = try reader.next() { try handle(r) }
        } catch {
            failAndRetry("protocol error: \(error)")
            return
        }
        // A record left half received (a lost GATT chunk) never completes: the keep-alive ends such a session.
        partialSince = reader.pendingBytes == 0 ? nil : (partialSince ?? Date())
    }

    /// When the current session started (link statistics) and since when a record has been half received.
    private var sessionSince: Date?
    private var partialSince: Date?

    private func handle(_ r: Record) throws {
        if let hs = handshake, session == nil {
            if r.kind == RecordKind.reject.rawValue {
                let reason = r.body.first ?? 0
                log("rejected by peripheral: \(reason)")
                if let p = peripheral, ForeignPeripherals.verdict(reason: reason, from: p.identifier, known: store.peripheralID,
                                                                  pairing: pairing != nil, earlierPairingRejects: pairingRejects) == .stranger {
                    // Another Tether phone that does not know this iPhone (#88): leave it alone and keep looking for ours.
                    log("another Tether phone (\(p.identifier)) refused this iPhone: ignored for \(Int(ForeignPeripherals.ignoreFor / 60)) min")
                    foreign.add(p.identifier, now: Date())
                    if pairing != nil { pairingRejects += 1; armPairingRejectTimer() }
                    disconnect(reason: "rejected \(reason) by another phone")
                    state = .searching
                    startIfReady()
                    return
                }
                switch reason {
                case 3 where pairing != nil:
                    // Pairing code expired or already used: stop this pairing attempt.
                    pairingExpired()
                    return
                case 2:
                    // The Android phone does not (currently) accept this iPhone. Keep our keys – the Android phone may only be
                    // busy with a test or restoring – but back off instead of retrying every 2 s.
                    delegate?.link(self, didFail: "The Android phone does not recognise this iPhone. If you unpaired it there, pair again.")
                    let overRemote = transport == "remote"
                    disconnect(reason: "rejected 2")
                    state = .searching   // waiting to retry, not still handshaking
                    if overRemote {
                        closeRemoteSocket()
                        remotePolicy.onRemote(connected: false)
                        scheduleRemoteReconnect("rejected 2")
                    } else {
                        scheduleRetry(after: 60)
                    }
                    return
                case 4:
                    let overRemote = transport == "remote"
                    disconnect(reason: "peripheral busy")
                    state = .searching   // waiting to retry, not still handshaking
                    if overRemote {
                        closeRemoteSocket()
                        remotePolicy.onRemote(connected: false)
                        scheduleRemoteReconnect("busy")
                    } else {
                        scheduleRetry(after: 5)
                    }
                    return
                default:
                    break
                }
                throw HandshakeError.rejected(reason)
            }
            let (s, fin) = try hs.receive(r)
            keys = hs.keys
            session = s
            write(fin.encoded())
            return
        }
        guard let session, let keys else { return }
        if handshake != nil {
            try CentralHandshake.verifyFinish(session, keys: keys, record: r)
            handshake = nil
            if pairing != nil {
                pairing = nil
                pairingRejectTimer?.cancel(); pairingRejectTimer = nil
                log("paired")
            }
            if transport == "remote" {
                remoteStatus = "connected"
                remotePolicy.onRemote(connected: true)
                remotePolicy.onTraffic(nowMs: nowMs())
                remoteAttempts = 0
                remoteRetryItem?.cancel(); remoteRetryItem = nil
                // Keep looking for Bluetooth: local is preferred and replaces remote when it connects.
                if !callsUp { central.scanForPeripherals(withServices: [TetherUUID.service], options: nil) }
            } else {
                if let p = peripheral { store.peripheralID = p.identifier }
                central.stopScan()
            }
            state = .connected(transport: transport)
            sessionSince = Date()
            restartsOnOpenConnection = 0
            log("session up over \(transport)")
            if transport == "l2cap" { l2capOpenFailed = false; upgradeTries = 0 } else if l2capOpenFailed { scheduleL2capUpgrade() }
            settingUp = false
            setupWatchdog?.cancel(); setupWatchdog = nil
            failures.removeAll()
            retryItem?.cancel(); retryItem = nil
            startKeepalive()
            return
        }
        let (ch, payload) = try session.open(r)
        switch ch {
        case Proto.channelControl:
            let h = try Control.header(payload)
            if h.t == MsgType.ping {
                if let b = try? Control.body(PingBody.self, from: payload) { sendNow(MsgType.pong, b, re: h.id) }
            } else if h.t == MsgType.pong, let b = try? Control.body(PingBody.self, from: payload) {
                // Our own keep-alive ping came back: the link's control round trip (call statistics).
                let now = Int64(Date().timeIntervalSince1970 * 1000)
                if now >= b.ts && now - b.ts < 30_000 { lastRoundTripMs = Int(now - b.ts) }
            }
            delegate?.link(self, didReceive: h, data: payload)
        case Proto.channelAudio:
            if let f = AudioFrame.parse(payload) { delegate?.link(self, didReceiveAudio: f) }
        default:
            break
        }
    }

    /**
     * The Android phone woke this app (a call, a text, 15 min of silence, or it has no session with us). Answer at
     * once: the phone closes a session that stays silent after a wake. With no session, or a session that does not
     * answer within [WakeCheck.answerSeconds], start a new one on the open connection: a suspended app is not told
     * that the channel closed (2026-11-25: 21 minutes without a session until the app was opened).
     */
    private func wokenByPhone() {
        let now = Date()
        switch WakeCheck.onWake(hasSession: session != nil, settingUp: settingUp) {
        case .answer:
            sendNow(MsgType.ping, PingBody(ts: Int64(now.timeIntervalSince1970 * 1000)))
            queue.asyncAfter(deadline: .now() + WakeCheck.answerSeconds) { [weak self] in
                guard let self, self.session != nil else { return }
                if WakeCheck.stale(lastReceived: self.lastReceivedAt, wokenAt: now) {
                    self.log("woken by the Android phone, but the session does not answer: starting a new one")
                    self.failAndRetry("no answer after a wake")
                }
            }
        case .newSession:
            log("woken by the Android phone without a session: setting one up")
            if let p = peripheral, p.state == .connected { failAndRetry("woken without a session") } else { reconnectSoon() }
        case .ignore:
            break
        }
    }

    private func startKeepalive() {
        keepalive?.cancel()
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now() + 25, repeating: 25)
        // Only a ping: no client-side timeout. While suspended this timer does not run, so on wake-up
        // a receive timestamp could look stale even though the link is fine. CoreBluetooth reports real disconnects.
        t.setEventHandler { [weak self] in
            guard let self else { return }
            if let p = self.partialSince, Date().timeIntervalSince(p) > 10 { self.failAndRetry("stream stalled mid-record"); return }
            self.sendNow(MsgType.ping, PingBody(ts: Int64(Date().timeIntervalSince1970 * 1000)))
        }
        t.resume()
        keepalive = t
    }
}

extension TetherLink: CBCentralManagerDelegate {
    public func centralManagerDidUpdateState(_ central: CBCentralManager) {
        switch central.state {
        case .poweredOn: startIfReady()
        case .unauthorized: state = .unauthorized
        default:
            disconnect(reason: "bluetooth \(central.state.rawValue)")
            state = .poweredOff
        }
    }

    public func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        if let ps = dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral], let p = ps.first {
            log("restored peripheral \(p.identifier) state \(p.state.rawValue)")
            peripheral = p
            p.delegate = self
            connectedThisAttempt = p.state == .connected
        }
    }

    public func centralManager(_ central: CBCentralManager, didDiscover p: CBPeripheral,
                               advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard isPaired else { return }
        if foreign.ignores(p.identifier, now: Date()) { return }
        if let cur = peripheral {
            if cur.state == .connected || cur.identifier == p.identifier && cur.state == .connecting { return }
            // The pending connect targets a stale identifier (Android phone Bluetooth reset / new address): switch.
            if cur.state == .connecting { central.cancelPeripheralConnection(cur) }
        }
        log("discovered \(p.identifier) rssi \(RSSI)")
        central.stopScan()
        connect(p)
    }

    public func centralManager(_ central: CBCentralManager, didConnect p: CBPeripheral) {
        connectWatchdog?.cancel(); connectWatchdog = nil
        connectedThisAttempt = true
        l2capOpenFailed = false; upgradeTries = 0
        log("connected \(p.identifier)")
        cancelledByUs = nil
        if transport == "remote", remoteConfig != nil {
            // Local is preferred, but an active call keeps its transport until it ends (setCallsUp starts Bluetooth again).
            if callsUp {
                log("local link connected during a remote call: remote kept")
                cancelledByUs = p.identifier
                peripheral = nil
                central.cancelPeripheralConnection(p)
                return
            }
            log("local link connected: replacing the remote session")
            stopRemote(reason: "local link connected", keepConfig: true)
        }
        state = .connecting
        if settingUp { return }
        settingUp = true
        armSetupWatchdog()
        p.discoverServices([TetherUUID.service])
    }

    public func centralManager(_ central: CBCentralManager, didFailToConnect p: CBPeripheral, error: Error?) {
        if transport == "remote" {
            log("local connect failed while remote is up: \(Self.describe(error))")
            if peripheral === p { peripheral = nil }
            scheduleRetry(after: 5)
            return
        }
        failAndRetry("connect failed: \(Self.describe(error))")
    }

    /// CoreBluetooth error with its code (CBError 6 = connection timeout / supervision timeout, 7 = peripheral
    /// disconnected, 14 = peer removed pairing info, 15 = encryption timed out…), for the link log.
    static func describe(_ error: Error?) -> String {
        guard let e = error as NSError? else { return "-" }
        return "\(e.domain) \(e.code): \(e.localizedDescription)"
    }

    public func centralManager(_ central: CBCentralManager, didDisconnectPeripheral p: CBPeripheral, error: Error?) {
        // The disconnect we caused ourselves (failAndRetry already reconnected): not a second failure.
        if cancelledByUs == p.identifier { cancelledByUs = nil; log("disconnected (by us)"); return }
        // A Bluetooth connect failed or ended while a remote session is up: the remote session stays, Bluetooth retries.
        if transport == "remote" {
            log("Bluetooth disconnected while remote is up: \(Self.describe(error))")
            if peripheral === p { peripheral = nil }
            scheduleRetry(after: 5)
            return
        }
        // A connect that never connected and ends without an error was cancelled by us (opening the app, the connect
        // watchdog): not a failure. Treating it as one tore down the connect that replaced it and, after three, put
        // the app into back-off right when it should connect (seen 2026-11-22 after closing and reopening the app).
        if error == nil && !connectedThisAttempt { log("pending connect cancelled"); return }
        guard p == peripheral || peripheral == nil else { return }
        log("disconnected: \(Self.describe(error))")
        disconnect(reason: "peripheral disconnected")
        state = isPaired ? .searching : .unpaired
        reconnectSoon()
    }
}

extension TetherLink: CBPeripheralDelegate {
    /// The Android phone changed its GATT database (Tether's service restarted): if we were still setting up, look again.
    public func peripheral(_ p: CBPeripheral, didModifyServices invalidatedServices: [CBService]) {
        guard invalidatedServices.contains(where: { $0.uuid == TetherUUID.service }) else { return }
        log("Android phone services changed")
        switch ServicesChanged.action(settingUp: settingUp && channel == nil, hasSession: session != nil, transport: transport) {
        case .rediscover:
            p.discoverServices([TetherUUID.service])
        case .checkSession:
            // Another app on the Android phone may have changed its GATT services; Tether restarting there closes the
            // L2CAP channel too, but a suspended app is not told (2026-11-25: 21 minutes without a session). Ask the
            // session to answer, as after a wake, and look the characteristics up again for the wake notification.
            let now = Date()
            refreshingCharacteristics = true
            p.discoverServices([TetherUUID.service])
            sendNow(MsgType.ping, PingBody(ts: Int64(now.timeIntervalSince1970 * 1000)))
            queue.asyncAfter(deadline: .now() + WakeCheck.answerSeconds) { [weak self] in
                guard let self, self.session != nil, self.transport == "l2cap" else { return }
                if WakeCheck.stale(lastReceived: self.lastReceivedAt, wokenAt: now) {
                    self.failAndRetry("Android phone services changed")
                } else {
                    self.log("the session still answers after the services change: kept")
                }
            }
        case .restart:
            // A GATT session uses the handles that changed; Tether restarted on the Android phone (an update): new session.
            failAndRetry("Android phone services changed")
        case .ignore:
            break
        }
    }

    public func peripheral(_ p: CBPeripheral, didDiscoverServices error: Error?) {
        guard let s = p.services?.first(where: { $0.uuid == TetherUUID.service }) else {
            if refreshingCharacteristics { refreshingCharacteristics = false; return }   // the session check decides
            failAndRetry("service not found"); return
        }
        p.discoverCharacteristics([TetherUUID.psm, TetherUUID.rx, TetherUUID.tx, TetherUUID.wake], for: s)
    }

    public func peripheral(_ p: CBPeripheral, didDiscoverCharacteristicsFor s: CBService, error: Error?) {
        if refreshingCharacteristics {
            // An L2CAP session kept across a services change: new handles for the wake notification, no new setup.
            refreshingCharacteristics = false
            for c in s.characteristics ?? [] {
                switch c.uuid {
                case TetherUUID.rx: rxChar = c
                case TetherUUID.tx: txChar = c
                case TetherUUID.wake: p.setNotifyValue(true, for: c)
                default: break
                }
            }
            return
        }
        for c in s.characteristics ?? [] {
            switch c.uuid {
            // Nothing here needs link encryption: Tether's own pairing secures the link, never a Bluetooth bond.
            case TetherUUID.psm: p.readValue(for: c)
            case TetherUUID.rx: rxChar = c
            case TetherUUID.tx: txChar = c
            case TetherUUID.wake: p.setNotifyValue(true, for: c) // notifications wake us when suspended
            default: break
            }
        }
    }

    public func peripheral(_ p: CBPeripheral, didUpdateValueFor c: CBCharacteristic, error: Error?) {
        if c.uuid == TetherUUID.psm {
            guard error == nil, let v = c.value, v.count >= 2 else {
                // No L2CAP without the PSM, but the link does not need it: an Android phone build that still asks for
                // encryption, a broken bond left by Bluetooth tethering ("insufficient encryption key size"), or a
                // GATT connection over the classic link all still work over the GATT transport.
                startGattFallback("PSM read failed: \(error?.localizedDescription ?? "empty")")
                if channel == nil, transport == "none", txChar == nil || rxChar == nil {
                    failAndRetry("PSM read failed: \(error?.localizedDescription ?? "empty")")
                }
                return
            }
            let psm = CBL2CAPPSM(UInt16(v[v.startIndex]) | UInt16(v[v.startIndex + 1]) << 8)
            log("opening L2CAP psm \(psm)")
            p.openL2CAPChannel(psm)
            let fallback = DispatchWorkItem { [weak self] in self?.startGattFallback("L2CAP timeout") }
            l2capTimer = fallback
            queue.asyncAfter(deadline: .now() + 6, execute: fallback)
        } else if c.uuid == TetherUUID.tx, let v = c.value {
            received(v)
        } else if c.uuid == TetherUUID.wake {
            wokenByPhone()
        }
    }

    public func peripheral(_ p: CBPeripheral, didOpen ch: CBL2CAPChannel?, error: Error?) {
        l2capTimer?.cancel(); l2capTimer = nil
        if channel != nil || transport != "none" {
            // Late or duplicate channel (e.g. GATT fallback already running): never restart a live session.
            let i: InputStream? = ch?.inputStream, o: OutputStream? = ch?.outputStream
            i?.close(); o?.close()
            return
        }
        guard let ch, error == nil else {
            startGattFallback("L2CAP open failed: \(error?.localizedDescription ?? "?")"); return
        }
        // The stream properties are optional in some SDKs; bind them through optionals.
        let maybeIn: InputStream? = ch.inputStream, maybeOut: OutputStream? = ch.outputStream
        guard let input = maybeIn, let output = maybeOut else { startGattFallback("L2CAP without streams"); return }
        channel = ch
        input.delegate = self
        output.delegate = self
        CFReadStreamSetDispatchQueue(input as CFReadStream, queue)
        CFWriteStreamSetDispatchQueue(output as CFWriteStream, queue)
        input.open()
        output.open()
        openTransport("l2cap")
    }

    private func startGattFallback(_ why: String) {
        guard channel == nil, transport == "none", let p = peripheral, let tx = txChar, rxChar != nil else { return }
        log("GATT fallback: \(why)")
        if L2capUpgrade.worthRetrying(why) { l2capOpenFailed = true }
        p.setNotifyValue(true, for: tx)
    }

    public func peripheral(_ p: CBPeripheral, didUpdateNotificationStateFor c: CBCharacteristic, error: Error?) {
        if c.uuid == TetherUUID.tx, c.isNotifying, channel == nil, transport == "none" { openTransport("gatt") }
    }

    public func peripheralIsReady(toSendWriteWithoutResponse p: CBPeripheral) { flush() }
}

extension TetherLink: StreamDelegate {
    public func stream(_ s: Stream, handle event: Stream.Event) {
        switch event {
        case .hasBytesAvailable:
            guard let input = s as? InputStream else { return }
            var buf = [UInt8](repeating: 0, count: 4096)
            while input.hasBytesAvailable {
                let n = input.read(&buf, maxLength: buf.count)
                if n <= 0 { break }
                received(Data(buf[0..<n]))
            }
        case .hasSpaceAvailable:
            flush()
        case .errorOccurred, .endEncountered:
            // Only the current channel's streams count (both of them report the end; a closed channel's late events
            // must not end the session that replaced it).
            guard let ch = channel, s === (ch.inputStream as Stream?) || s === (ch.outputStream as Stream?) else { return }
            failAndRetry("L2CAP stream ended")
        default:
            break
        }
    }
}

// MARK: - Remote mode (tether-relay/1)

extension TetherLink {
    private func nowMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

    /// True while a Bluetooth session is present or being set up (local is preferred over remote).
    private func localLinkPresent() -> Bool {
        if transport == "remote" { return false }
        return settingUp || channel != nil || session != nil || handshake != nil || transport != "none" ||
            peripheral?.state == .connected || state.isConnected
    }

    private func startRemoteTicker() {
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now() + 2, repeating: 2)
        t.setEventHandler { [weak self] in self?.remoteTick() }
        t.resume()
        remoteTicker = t
    }

    private func startRemotePathMonitor() {
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { [weak self] path in
            self?.queue.async {
                guard let self else { return }
                if path.status == .satisfied {
                    self.remoteTick()
                } else {
                    self.log("remote: no network")
                }
            }
        }
        monitor.start(queue: DispatchQueue(label: "tether.remote.path"))
        remotePathMonitor = monitor
    }

    /// Local-first policy (protocol/TRANSPORT.md): Bluetooth wins; remote starts after 10 s without it and
    /// never closes while a call is up; when Bluetooth returns, remote closes after the link is quiet.
    private func remoteTick() {
        guard isPaired, let cfg = remoteConfig, cfg.pairing != nil else {
            if transport == "remote" || remoteSocket != nil {
                stopRemote(reason: "remote config cleared", keepConfig: false)
            } else {
                remoteStatus = "off"
            }
            return
        }
        let now = nowMs()
        remotePolicy.onLocal(up: localLinkPresent(), nowMs: now)
        remotePolicy.onCall(callsUp)
        remotePolicy.onRemote(connected: transport == "remote" || remoteSocket != nil)
        if remotePolicy.desired(nowMs: now) == .remote, transport != "remote", remoteSocket == nil,
           !remoteConnecting, remoteRetryItem == nil {
            startRemote(reason: "local link is not available")
        }
        if remotePolicy.shouldCloseRemote(nowMs: now), transport == "remote" {
            stopRemote(reason: "local link is back", keepConfig: true)
        }
        if remoteStatus == "off" { remoteStatus = "waiting" }
    }

    private func startRemote(reason: String) {
        guard isPaired, let cfg = remoteConfig, cfg.pairing != nil, transport != "remote" else { return }
        guard remoteSocket == nil, !remoteConnecting, remoteRetryItem == nil else { return }
        if reason != "remote pairing", localLinkPresent() { return }
        remoteConnecting = true
        remoteStatus = "connecting"
        log("remote: \(reason): joining room")
        guard let url = URL(string: cfg.relay + "/v1/rooms/join") else {
            remoteConnecting = false
            scheduleRemoteReconnect("bad relay URL")
            return
        }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = RemoteHTTP.joinBody(room: cfg.room, secret: cfg.secret, role: "client")
        request.timeoutInterval = 15
        URLSession.shared.dataTask(with: request) { [weak self] data, response, error in
            guard let self else { return }
            self.queue.async {
                guard self.remoteConfig == cfg, self.isPaired, self.remoteConnecting else {
                    self.remoteConnecting = false
                    return
                }
                if let error {
                    self.remoteConnecting = false
                    self.scheduleRemoteReconnect("join: \(error.localizedDescription)")
                    return
                }
                let status = (response as? HTTPURLResponse)?.statusCode ?? 0
                guard let data, (200..<300).contains(status), let join = RemoteHTTP.parseJoin(data) else {
                    let message = data.flatMap(RemoteHTTP.parseError) ?? "server error \(status)"
                    self.remoteConnecting = false
                    self.scheduleRemoteReconnect(message)
                    return
                }
                if let expiry = join.roomExpiresAtMs { self.updateRemoteExpiry(expiry) }
                self.openRemoteSocket(cfg: cfg, ticket: join.ticket)
            }
        }.resume()
    }

    private func updateRemoteExpiry(_ expiry: Int64) {
        guard var cfg = remoteConfig, cfg.expiresAtMs != expiry else { return }
        cfg.expiresAtMs = expiry
        remoteConfig = cfg
        (store as? RemoteConfigStore)?.remoteConfig = cfg
    }

    private func openRemoteSocket(cfg: RemoteConfig, ticket: String) {
        guard remoteConnecting else { return }
        guard let url = RemoteHTTP.wsURL(relay: cfg.relay) else {
            remoteConnecting = false
            scheduleRemoteReconnect("bad relay URL")
            return
        }
        let configuration = URLSessionConfiguration.default
        configuration.waitsForConnectivity = false
        let session = URLSession(configuration: configuration, delegate: self, delegateQueue: nil)
        remoteURLSession = session
        var request = URLRequest(url: url)
        request.setValue("Bearer \(ticket)", forHTTPHeaderField: "Authorization")
        let task = session.webSocketTask(with: request)
        task.maximumMessageSize = 200_000
        remoteSocket = task
        remoteSocketOpen = false
        remotePeerReady = false
        task.resume()
        receiveRemote(task)
        armRemotePeerWatchdog(for: task)
    }

    private func receiveRemote(_ task: URLSessionWebSocketTask) {
        task.receive { [weak self] result in
            guard let self else { return }
            switch result {
            case .success(let message):
                self.queue.async {
                    guard self.remoteSocket === task else { return }
                    switch message {
                    case .data(let data):
                        self.received(data)
                    case .string(let text):
                        self.handleRemoteText(text)
                    @unknown default:
                        break
                    }
                    self.receiveRemote(task)
                }
            case .failure(let error):
                self.queue.async { self.remoteSocketClosed(task, reason: error.localizedDescription) }
            }
        }
    }

    private func handleRemoteText(_ text: String) {
        remotePolicy.onTraffic(nowMs: nowMs())
        guard let event = RemoteEvent.parse(text) else { return }
        switch event {
        case .peer(let peerState):
            if peerState == "joined" {
                remotePeerReady = true
                remoteWatchdog?.cancel(); remoteWatchdog = nil
                remoteStatus = "handshaking"
                if let cfg = remoteConfig { beginRemoteSession(cfg) }
            } else if peerState == "left" {
                remotePeerReady = false
                endRemoteSession()
                if transport == "remote" {
                    resetSession(reason: "remote peer left")
                    remoteStatus = "waiting"
                    state = isPaired ? .searching : .unpaired
                }
                if let task = remoteSocket { armRemotePeerWatchdog(for: task) }
            }
        // WebRTC signaling (SDP, ICE) and the gateway's one path decision, relayed verbatim.
        case .opaque(let signal):
            guard let rtc = RtcSignal.parse(signal) else { return }
            if rtc.kind == .use {
                if let path = rtc.path { applyRemoteDecision(path) }
            } else {
                remoteCarrier?.accept(rtc)
            }
        case .pong:
            break
        default:
            break
        }
    }

    /// Offers the data channel (if the app has a WebRTC carrier) and waits for the gateway's decision.
    private func beginRemoteSession(_ cfg: RemoteConfig) {
        endRemoteSession()
        remotePathPolicy.onPeerJoined(nowMs: nowMs())
        remotePath = .pending
        remotePathName = "negotiating"
        if let factory = remoteCarrierFactory, let carrier = factory() {
            remoteCarrier = carrier
            carrier.onSignal = { [weak self] text in self?.sendRemoteText(text) ?? false }
            carrier.onOpen = { [weak self] in
                guard let self else { return }
                self.queue.async {
                    self.remotePathPolicy.onDataChannelOpen(nowMs: self.nowMs())
                    self.log("remote: data channel open, waiting for the gateway's decision")
                }
            }
            carrier.onMessage = { [weak self] data in
                guard let self else { return }
                self.queue.async {
                    // The gateway's HELLO can cross the channel before this side delivered the
                    // session (the `use` decision travels on the WebSocket, a different pipe), so
                    // the first records wait here instead of being dropped.
                    guard self.remotePath == .dataChannel else {
                        if self.earlyCarrier.count < 64 { self.earlyCarrier.append(data) }
                        return
                    }
                    self.remotePolicy.onTraffic(nowMs: self.nowMs())
                    self.received(data)
                }
            }
            carrier.onClosed = { [weak self] why in
                guard let self else { return }
                self.queue.async { self.remoteCarrierLost(why) }
            }
            carrier.onFailed = { [weak self] why in
                guard let self else { return }
                self.queue.async { self.remoteCarrierLost(why) }
            }
            carrier.onState = { [weak self] value in
                guard let self else { return }
                self.queue.async { self.log("remote: \(value)") }
            }
            fetchTurn(cfg) { [weak self] servers in
                guard let self else { return }
                self.queue.async {
                    guard self.remoteCarrier === carrier else { return }
                    carrier.start(iceServers: servers, offer: false)
                }
            }
        } else {
            self.log("remote: no WebRTC carrier in this app; using the relay")
            remotePathPolicy.noCarrier()
            deliverRemotePath()
            return
        }
        let deadline = DispatchWorkItem { [weak self] in
            guard let self else { return }
            guard self.remotePath == .pending else { return }
            self.log("remote: the gateway did not decide in \(RemoteGatewayTiming.pathDeadlineMs) ms; using the relay")
            self.remotePathPolicy.onDataChannelFailed(nowMs: self.nowMs())
            self.deliverRemotePath()
        }
        remotePathDeadline = deadline
        queue.asyncAfter(deadline: .now() + .milliseconds(Int(RemoteGatewayTiming.pathDeadlineMs)), execute: deadline)
    }

    /// The gateway's `use` decision: the session's records move to that carrier (once).
    private func applyRemoteDecision(_ path: RtcSignal.Path) {
        guard remotePath == .pending else { return }
        remotePathPolicy.onDecision(path, nowMs: nowMs())
        deliverRemotePath()
    }

    /// Opens the Tether session on the decided carrier and sends whatever is already buffered.
    private func deliverRemotePath() {
        remotePathDeadline?.cancel(); remotePathDeadline = nil
        let decided = remotePathPolicy.path(nowMs: nowMs())
        guard decided != .pending else { return }
        remotePath = decided
        remotePathName = decided == .dataChannel ? "webrtc" : "ws"
        remoteStatus = remotePathName
        log("remote: session over \(decided == .dataChannel ? "the WebRTC data channel" : "the WebSocket relay")")
        if transport == "none", session == nil, handshake == nil {
            openTransport("remote")
        }
        if !earlyCarrier.isEmpty {
            let waiting = earlyCarrier
            earlyCarrier.removeAll()
            for data in waiting { received(data) }
        }
        flushRemote()
    }

    /// The data channel went away: end this Tether session and continue on the relay it always has.
    private func remoteCarrierLost(_ why: String) {
        log("remote: \(why)")
        remotePathPolicy.onDataChannelFailed(nowMs: nowMs())
        remoteCarrier?.close()
        remoteCarrier = nil
        if remotePath == .dataChannel {
            resetSession(reason: "webrtc lost")
            remotePath = .webSocket
            remotePathName = "ws"
            remoteStatus = "ws"
            if isPaired, remoteSocketOpen { openTransport("remote") }
        } else if remotePath == .pending {
            deliverRemotePath()
        }
    }

    private func endRemoteSession() {
        remotePathDeadline?.cancel(); remotePathDeadline = nil
        remoteCarrier?.close()
        remoteCarrier = nil
        remotePathPolicy.reset()
        remotePath = .pending
        remotePathName = "none"
        earlyCarrier.removeAll()
    }

    /// Relays one signaling frame on the WebSocket (the server forwards text byte-for-byte).
    private func sendRemoteText(_ text: String) -> Bool {
        guard remoteSocketOpen, let task = remoteSocket else { return false }
        task.send(.string(text)) { _ in }
        return true
    }

    /// `POST /v1/turn`: short-lived TURN credentials; without them the relay carries the session.
    private func fetchTurn(_ cfg: RemoteConfig, then: @escaping ([IceServerConfig]) -> Void) {
        guard let url = URL(string: cfg.relay + "/v1/turn") else { return then([]) }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = RemoteHTTP.secretBody(room: cfg.room, secret: cfg.secret)
        request.timeoutInterval = 10
        URLSession.shared.dataTask(with: request) { data, response, _ in
            let status = (response as? HTTPURLResponse)?.statusCode ?? 0
            guard (200..<300).contains(status), let data else { return then([]) }
            then(TurnConfig.parse(data))
        }.resume()
    }

    private func armRemotePeerWatchdog(for task: URLSessionWebSocketTask) {
        remoteWatchdog?.cancel()
        let item = DispatchWorkItem { [weak self] in
            guard let self, self.remoteSocket === task, !self.remotePeerReady, self.transport != "remote" else { return }
            self.log("remote: no peer yet, reconnecting")
            self.closeRemoteSocket()
            self.remotePolicy.onRemote(connected: false)
            if self.transport == "remote" {
                self.resetSession(reason: "remote peer timeout")
                self.state = self.isPaired ? .searching : .unpaired
            }
            self.remoteConnecting = false
            self.scheduleRemoteReconnect("peer timeout")
        }
        remoteWatchdog = item
        queue.asyncAfter(deadline: .now() + 20, execute: item)
    }

    /// Sends the buffered Tether record(s) over the session's carrier: the data channel when the
    /// gateway chose it, otherwise one binary WebSocket frame (records are written one at a time).
    private func flushRemote() {
        if remotePath == .dataChannel, let carrier = remoteCarrier {
            if outBuffer.isEmpty { return }
            let chunk = outBuffer
            outBuffer = Data()
            audioBacklog = 0
            remotePolicy.onTraffic(nowMs: nowMs())
            if !carrier.send(chunk) {
                remoteCarrierLost("the data channel refused a record")
            }
            return
        }
        guard remoteSocketOpen, let task = remoteSocket else { return }
        if outBuffer.isEmpty { return }
        let chunk = outBuffer
        outBuffer = Data()
        audioBacklog = 0
        remotePolicy.onTraffic(nowMs: nowMs())
        task.send(.data(chunk)) { [weak self] error in
            guard let error else { return }
            self?.queue.async {
                guard let self, self.remoteSocket === task else { return }
                self.log("remote send failed: \(error.localizedDescription)")
                self.remoteSocketClosed(task, reason: "send: \(error.localizedDescription)")
            }
        }
    }

    private func closeRemoteSocket() {
        endRemoteSession()
        remoteWatchdog?.cancel(); remoteWatchdog = nil
        let task = remoteSocket
        remoteSocket = nil
        remoteSocketOpen = false
        remoteConnecting = false
        remotePeerReady = false
        remoteURLSession?.invalidateAndCancel()
        remoteURLSession = nil
        remotePath = .pending
        remotePathName = "none"
        task?.cancel(with: .normalClosure, reason: nil)
    }

    private func remoteSocketClosed(_ task: URLSessionWebSocketTask, reason: String) {
        guard remoteSocket === task else { return }
        remoteSocket = nil
        remoteSocketOpen = false
        remoteConnecting = false
        remotePeerReady = false
        endRemoteSession()
        remoteWatchdog?.cancel(); remoteWatchdog = nil
        remoteURLSession?.invalidateAndCancel()
        remoteURLSession = nil
        remotePolicy.onRemote(connected: false)
        if transport == "remote" {
            resetSession(reason: "remote \(reason)")
            state = isPaired ? .searching : .unpaired
        }
        remoteStatus = "reconnecting"
        scheduleRemoteReconnect(reason)
    }

    private func stopRemote(reason: String, keepConfig: Bool) {
        remoteRetryItem?.cancel(); remoteRetryItem = nil
        closeRemoteSocket()
        remotePolicy.onRemote(connected: false)
        if transport == "remote" {
            resetSession(reason: reason)
            state = isPaired ? .searching : .unpaired
        }
        if !keepConfig {
            remoteConfig = nil
            (store as? RemoteConfigStore)?.remoteConfig = nil
            remoteStatus = "off"
        } else {
            remoteStatus = remoteConfig == nil ? "off" : "waiting"
        }
    }

    private func scheduleRemoteReconnect(_ reason: String) {
        guard isPaired, remoteConfig != nil else { return }
        remoteRetryItem?.cancel()
        remoteAttempts += 1
        let delays: [Double] = [1, 2, 5, 10, 30]
        let base = delays[min(max(remoteAttempts - 1, 0), delays.count - 1)]
        let delay = base + Double.random(in: 0...0.5)
        remoteStatus = "reconnecting"
        log("remote: reconnecting in \(Int(delay)) s (\(reason))")
        let item = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.remoteRetryItem = nil
            self.remoteTick()
            if self.remoteSocket == nil, !self.remoteConnecting, self.isPaired, self.remoteConfig != nil,
               self.transport != "remote", self.remotePolicy.desired(nowMs: self.nowMs()) == .remote {
                self.startRemote(reason: "reconnect")
            }
        }
        remoteRetryItem = item
        queue.asyncAfter(deadline: .now() + delay, execute: item)
    }
}

extension TetherLink: URLSessionWebSocketDelegate {
    public func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask, didOpenWithProtocol protocol: String?) {
        queue.async {
            guard self.remoteSocket === webSocketTask else { return }
            self.remoteSocketOpen = true
            self.remoteConnecting = false
            self.remoteAttempts = 0
            self.remotePolicy.onRemote(connected: true)
            self.remoteStatus = "waiting"
            if !self.state.isConnected { self.state = self.isPaired ? .connecting : .unpaired }
            if !self.outBuffer.isEmpty { self.flushRemote() }
        }
    }

    public func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask, didCloseWith closeCode: URLSessionWebSocketTask.CloseCode, reason: Data?) {
        queue.async { self.remoteSocketClosed(webSocketTask, reason: "closed \(closeCode.rawValue)") }
    }

    public func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let ws = task as? URLSessionWebSocketTask, let error else { return }
        queue.async { self.remoteSocketClosed(ws, reason: error.localizedDescription) }
    }
}

#endif
