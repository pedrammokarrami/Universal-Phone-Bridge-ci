import Foundation
import TetherCore

/// The carrier this build provides: WebRTC when the framework is linked, nothing otherwise (the
/// session then stays on the WebSocket relay, and the app still builds and runs).
enum RemoteWebRTCFactory {
    static func make() -> RemoteDataCarrier? {
        #if canImport(WebRTC)
        return RemoteWebRTC()
        #else
        return nil
        #endif
    }
}

#if canImport(WebRTC)
import WebRTC

/// The iPhone's WebRTC carrier (protocol/REMOTE.md §6, `tether-rtc/1`).
///
/// The gateway (the Android phone) creates the offer and the ordered, reliable data channel; this
/// side answers and receives. The same sealed Tether records travel on it, so the Tether handshake
/// and its AES-256-GCM records protect the content while DTLS protects the packets. No audio track
/// is created: voice already travels as sealed Tether audio records on this channel, and the app
/// takes no second microphone path.
///
/// Everything happens on `queue`; the stack's callbacks are hopped onto it. A failure is reported
/// through `onFailed`, and `TetherLink` then keeps the session on the WebSocket relay.
final class RemoteWebRTC: NSObject, RemoteDataCarrier {
    var onOpen: (() -> Void)?
    var onMessage: ((Data) -> Void)?
    var onClosed: ((String) -> Void)?
    var onFailed: ((String) -> Void)?
    var onState: ((String) -> Void)?
    var onSignal: ((String) -> Bool)?

    private let factory: RTCPeerConnectionFactory
    private let queue = DispatchQueue(label: "tether.remote.webrtc")
    private let constraints = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
    private var peer: RTCPeerConnection?
    private var channel: RTCDataChannel?
    private var pending: [RTCIceCandidate] = []
    private var closed = false

    private(set) var state: String = "new"

    override init() {
        RTCInitializeSSL()
        let encoder = RTCDefaultVideoEncoderFactory()
        let decoder = RTCDefaultVideoDecoderFactory()
        factory = RTCPeerConnectionFactory(encoderFactory: encoder, decoderFactory: decoder)
        super.init()
    }

    func start(iceServers: [IceServerConfig], offer: Bool) {
        queue.async {
            guard !self.closed else { return }
            let servers = iceServers.map { server -> RTCIceServer in
                RTCIceServer(urlStrings: [server.url], username: server.username, credential: server.password)
            }
            let config = RTCConfiguration()
            config.iceServers = servers
            config.sdpSemantics = .unifiedPlan
            config.bundlePolicy = .maxBundle
            config.rtcpMuxPolicy = .require
            config.iceTransportPolicy = .all
            config.tcpCandidatePolicy = .disabled
            config.continualGatheringPolicy = .gatherContinually
            // The stack's default certificate (ECDSA) is what Tether uses; nothing to override here.
            guard let peer = self.factory.peerConnection(with: config, constraints: self.constraints,
                                                         delegate: self) else {
                self.fail("the WebRTC stack refused a peer connection")
                return
            }
            self.peer = peer
            self.state = offer ? "offering" : "answering"
            self.onState?(self.state)
            if offer {
                self.createChannel(on: peer)
                self.sendOffer(restart: false)
            }
        }
    }

    func accept(_ signal: RtcSignal) {
        queue.async {
            guard !self.closed, let peer = self.peer else { return }
            switch signal.kind {
            case .offer:
                guard let text = signal.sdp else { return }
                let sdp = RTCSessionDescription(type: .offer, sdp: text)
                peer.setRemoteDescription(sdp) { [weak self] error in
                    guard let self else { return }
                    self.queue.async {
                        if let error { return self.fail("setRemote(offer): \(error.localizedDescription)") }
                        self.createAnswer(on: peer)
                    }
                }
            case .answer:
                guard let text = signal.sdp else { return }
                let sdp = RTCSessionDescription(type: .answer, sdp: text)
                peer.setRemoteDescription(sdp) { [weak self] error in
                    guard let self else { return }
                    self.queue.async {
                        if let error { return self.fail("setRemote(answer): \(error.localizedDescription)") }
                        self.flushCandidates()
                    }
                }
            case .ice:
                guard let text = signal.candidate else { return }
                self.add(RTCIceCandidate(sdp: text, sdpMLineIndex: Int32(signal.sdpMLineIndex), sdpMid: signal.sdpMid))
            case .use:
                break // the gateway decides; this side only obeys `TetherLink`'s decision
            case .bye:
                self.close()
            }
        }
    }

    func send(_ data: Data) -> Bool {
        guard let channel, channel.readyState == .open, !closed else { return false }
        return channel.sendData(RTCDataBuffer(data: data, isBinary: true))
    }

    func restartIce() {
        queue.async {
            guard !self.closed, self.peer != nil else { return }
            self.sendOffer(restart: true)
        }
    }

    func close() {
        queue.async {
            guard !self.closed else { return }
            self.closed = true
            self.channel?.close()
            self.channel = nil
            self.peer?.close()
            self.peer = nil
            self.state = "closed"
        }
    }

    private func createChannel(on peer: RTCPeerConnection) {
        let config = RTCDataChannelConfiguration()
        config.isOrdered = true
        config.isNegotiated = false
        channel = peer.dataChannel(forLabel: "tether", configuration: config)
        channel?.delegate = self
    }

    private func sendOffer(restart: Bool) {
        guard let peer else { return }
        // A renegotiation after a network change; the constraints stay the default ones (the gateway
        // drives ICE restarts, this side only answers and, if asked, offers again).
        peer.offer(for: constraints) { [weak self] description, error in
            guard let self else { return }
            self.queue.async {
                if let error { return self.fail("offer: \(error.localizedDescription)") }
                guard let description else { return self.fail("offer: no SDP") }
                peer.setLocalDescription(description) { [weak self] error in
                    guard let self else { return }
                    self.queue.async {
                        if let error { return self.fail("setLocal(offer): \(error.localizedDescription)") }
                        self.sendLocal(kind: .offer)
                    }
                }
            }
        }
    }

    private func createAnswer(on peer: RTCPeerConnection) {
        peer.answer(for: constraints) { [weak self] description, error in
            guard let self else { return }
            self.queue.async {
                if let error { return self.fail("answer: \(error.localizedDescription)") }
                guard let description else { return self.fail("answer: no SDP") }
                peer.setLocalDescription(description) { [weak self] error in
                    guard let self else { return }
                    self.queue.async {
                        if let error { return self.fail("setLocal(answer): \(error.localizedDescription)") }
                        self.sendLocal(kind: .answer)
                    }
                }
            }
        }
    }

    private func sendLocal(kind: RtcSignal.Kind) {
        guard let sdp = peer?.localDescription?.sdp else { return fail("no local description") }
        guard let text = RtcSignal(kind: kind, sdp: sdp).encode() else {
            return fail("the \(kind.rawValue) SDP is too large to relay (\(sdp.utf8.count) bytes)")
        }
        if onSignal?(text) != true { fail("the \(kind.rawValue) could not be relayed") }
    }

    private func add(_ candidate: RTCIceCandidate) {
        guard let peer else { return }
        if peer.remoteDescription == nil {
            if pending.count < 32 { pending.append(candidate) }
            return
        }
        peer.add(candidate) { _ in }
    }

    private func flushCandidates() {
        guard let peer else { return }
        for candidate in pending { peer.add(candidate) { _ in } }
        pending.removeAll()
    }

    private func fail(_ why: String) {
        guard !closed else { return }
        state = "failed"
        onState?(why)
        onFailed?(why)
    }
}

extension RemoteWebRTC: RTCPeerConnectionDelegate {
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange stateChanged: RTCSignalingState) {}

    func peerConnection(_ peerConnection: RTCPeerConnection, didAdd stream: RTCMediaStream) {}

    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove stream: RTCMediaStream) {}

    func peerConnectionShouldNegotiate(_ peerConnection: RTCPeerConnection) {
        // Only the gateway offers; a second offer here would fork the negotiation.
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceConnectionState) {
        queue.async {
            let name: String
            switch newState {
            case .checking: name = "checking"
            case .connected: name = "connected"
            case .completed: name = "completed"
            case .failed: name = "failed"
            case .disconnected: name = "disconnected"
            case .closed: name = "closed"
            case .new: name = "new"
            case .count: name = "count"
            @unknown default: name = "unknown"
            }
            self.state = "ice \(name)"
            self.onState?(self.state)
            if newState == .failed { self.fail("ICE failed") }
        }
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceGatheringState) {
        onState?("gathering \(newState == .complete ? "complete" : newState == .gathering ? "gathering" : "new")")
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didGenerate candidate: RTCIceCandidate) {
        guard let text = RtcSignal(kind: .ice, candidate: candidate.sdp, sdpMid: candidate.sdpMid,
                                   sdpMLineIndex: Int(candidate.sdpMLineIndex)).encode() else { return }
        _ = onSignal?(text)
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove candidates: [RTCIceCandidate]) {}

    func peerConnection(_ peerConnection: RTCPeerConnection, didOpen dataChannel: RTCDataChannel) {
        channel = dataChannel
        dataChannel.delegate = self
    }
}

extension RemoteWebRTC: RTCDataChannelDelegate {
    func dataChannelDidChangeState(_ dataChannel: RTCDataChannel) {
        queue.async {
            switch dataChannel.readyState {
            case .open:
                self.state = "open"
                self.onState?("data channel open")
                self.onOpen?()
            case .closed:
                guard !self.closed else { return }
                self.state = "closed"
                self.onClosed?("the data channel closed")
            default:
                break
            }
        }
    }

    func dataChannel(_ dataChannel: RTCDataChannel, didReceiveMessageWith buffer: RTCDataBuffer) {
        guard buffer.isBinary else { return }
        let data = buffer.data
        queue.async { self.onMessage?(data) }
    }
}
#endif
