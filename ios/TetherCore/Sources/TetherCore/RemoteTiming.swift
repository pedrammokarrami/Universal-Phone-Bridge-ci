import Foundation

/// Timing shared by the two apps' carrier decision (protocol/REMOTE.md §6). The gateway announces
/// its decision; the client waits this long for it before it falls back to the WebSocket relay, so
/// a gateway whose signaling is wedged cannot leave the iPhone waiting for a data channel that
/// will never be used.
public enum RemoteGatewayTiming {
    public static let pathDeadlineMs: Int64 = 4_000
}
