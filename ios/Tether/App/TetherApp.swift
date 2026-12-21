import Intents
import PushKit
import UserNotifications
import Perception
import SwiftUI
import TetherCore
import UIKit

final class AppDelegate: NSObject, UIApplicationDelegate {
    /// The app is being terminated while it still ran (swiped away from the foreground or a running background):
    /// calls stop reaching this iPhone until it is opened again, so say so.
    func applicationWillTerminate(_ application: UIApplication) {
        MainActor.assumeIsolatedCompat {
            guard AppModel.shared.link.isPaired else { return }
            let c = UNMutableNotificationContent()
            c.title = String(localized: "Calls paused")
            c.body = String(localized: "The app was closed. Open it again to keep receiving calls and messages from your Android phone.")
            UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: "app-closed", content: c,
                trigger: UNTimeIntervalNotificationTrigger(timeInterval: 1, repeats: false)))
        }
    }

    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        // Create the model (and with it the CBCentralManager) right away: when iOS relaunches us in the
        // background for a Bluetooth event, state restoration needs the manager during launch.
        Notifications.shared.setUp()
        MainActor.assumeIsolatedCompat {
            _ = AppModel.shared.calls // CXProvider must exist before a call can be reported
            if !AppModel.runningTests { RemotePush.shared.setUp() }
        }
        return true
    }
}

/// Simple navigation requests (e.g. tapping an SMS notification).
@MainActor @Perceptible
final class Router {
    static let shared = Router()
    var tab: Tab = .messages
    var openThread: Int64?

    enum Tab: Hashable { case recents, contacts, keypad, messages, link }

    func open(thread: Int64) {
        tab = .messages
        openThread = thread
    }

    /// A number to call that came from outside the app, waiting for the owner's tap ("Call …?").
    var dialRequest: DialRequest?
    /// A number for the Keypad to show (the Keypad takes it and clears it).
    var keypadNumber: String?
    /// A call waiting for its SIM (Link › SIM for calls › Ask every time): the dialog of `CallSimQuestion`.
    var simRequest: DialRequest?

    struct DialRequest: Identifiable, Equatable {
        let id = UUID()
        let number: String
    }

    /// A pairing link (`tether://pair?c=…`, the Android phone's QR code opened from the Camera app) waiting for
    /// the owner's tap ("Pair with …?").
    var pairRequest: PairRequest?

    struct PairRequest: Identifiable, Equatable {
        let id = UUID()
        let code: PairingCode
        let remote: RemotePairing?
    }

    /// tel: / telprompt: (as the default calling app), tether:// call links and tether://pair links. Any web page
    /// can open these, so they never dial or pair by themselves: the owner confirms.
    func open(url: URL) {
        if PairingCode.isPairLink(url.absoluteString) {
            tab = .link
            // Never log the link: it holds the pairing token (and, in remote mode, the room secret).
            if let code = PairingCode.parse(url.absoluteString) {
                let remote = RemotePairing.parse(url.absoluteString)
                if RemotePairing.hasRemoteItems(url.absoluteString), remote == nil {
                    AppModel.shared.lastError = String(localized: "That remote pairing link is not valid. Show a new code on the Android phone and scan it again.")
                } else {
                    pairRequest = PairRequest(code: code, remote: remote)
                }
            } else {
                AppModel.shared.lastError = String(localized: "That pairing code is incomplete. Show a new code on the Android phone and scan it again.")
            }
            return
        }
        guard let n = DialLink.number(from: url) else { return }
        ask(n)
    }

    /// A tap in the Phone app's Recents, Siri or the Contacts app: an INStartCallIntent. The owner chose to call
    /// in system UI, so it dials at once when the Android phone is linked (waiting a few seconds for the link
    /// after a cold launch), and asks otherwise.
    func continueActivity(_ activity: NSUserActivity) {
        guard let n = Router.number(from: activity.interaction?.intent) else { return }
        callNow(n)
    }

    /// The number of a call intent from system UI (the first contact's handle), if it is dialable.
    nonisolated static func number(from intent: INIntent?) -> String? {
        let handle = (intent as? INStartCallIntent)?.contacts?.first?.personHandle?.value
            ?? (intent as? INStartAudioCallIntent)?.contacts?.first?.personHandle?.value
        return handle.flatMap(DialLink.dialable)
    }

    /// Half-second checks for the link before `callNow` asks instead (shortened by the unit tests).
    @PerceptionIgnored var linkWaitTries = 16

    /// Dials at once if the link comes up within a few seconds, else asks.
    func callNow(_ number: String) {
        Task { @MainActor in
            let m = AppModel.shared
            for _ in 0..<linkWaitTries where !m.linkState.isConnected { try? await Task.sleep(for: .milliseconds(500)) }
            if m.linkState.isConnected && m.callScreen == nil { m.call(number) } else { ask(number) }
        }
    }

    func ask(_ number: String) {
        tab = .keypad
        dialRequest = DialRequest(number: number)
    }

    /// A number to write to (from a bubble's phone-number menu).
    var composeTo: String?
    func compose(to number: String) {
        tab = .messages
        composeTo = number
    }
}

/**
 * PushKit for real incoming calls in remote mode (protocol/REMOTE.md §3.2). The signaling server sends a
 * VoIP push only when the iPhone is offline and a real call is coming; the payload holds only the room id.
 * The app wakes, connects the end-to-end encrypted remote link and fetches `call.state`; the existing
 * CallController then reports the real call to CallKit. Never used for SMS or a made-up call.
 *
 * The PushKit token is metadata kept by the signaling server; it is uploaded over HTTPS with the room
 * secret and is never written to a file or committed. No credentials live in the app.
 */
final class RemotePush: NSObject, PKPushRegistryDelegate {
    static let shared = RemotePush()

    private var registry: PKPushRegistry?
    private var token: String?
    private var lastUploaded: String?

    /// Call once at launch (main thread): registers for VoIP pushes. No prompt, no permission dialog.
    func setUp() {
        guard registry == nil else { return }
        let r = PKPushRegistry(queue: .main)
        r.delegate = self
        r.desiredPushTypes = [.voIP]
        registry = r
    }

    /// Room or token changed (pair, unpair, token arrival, remote connected): tell the signaling server.
    func refresh() {
        DispatchQueue.main.async { MainActor.assumeIsolatedCompat { self.uploadIfNeeded() } }
    }

    private func uploadIfNeeded() {
        MainActor.assumeIsolatedCompat { [self] in
            guard let token, let cfg = (AppModel.shared.identity as? RemoteConfigStore)?.remoteConfig?.pairing else { return }
            let key = "\(cfg.room)|\(cfg.secret)|\(token)"
            if lastUploaded == key { return }
            guard let url = URL(string: cfg.relay + "/v1/rooms/push"),
                  let body = RemoteHTTP.pushBody(room: cfg.room, secret: cfg.secret, role: "client", token: token) else { return }
            var request = URLRequest(url: url)
            request.httpMethod = "POST"
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = body
            request.timeoutInterval = 15
            URLSession.shared.dataTask(with: request) { [weak self] _, response, error in
                let status = (response as? HTTPURLResponse)?.statusCode ?? 0
                if error == nil, (200..<300).contains(status) {
                    DispatchQueue.main.async { MainActor.assumeIsolatedCompat { self?.lastUploaded = key } }
                } else {
                    NSLog("[remote] push token upload failed: %@", error?.localizedDescription ?? "HTTP \(status)")
                }
            }.resume()
        }
    }

    func pushRegistry(_ registry: PKPushRegistry, didUpdate pushCredentials: PKPushCredentials, for type: PKPushType) {
        let hex = pushCredentials.token.map { String(format: "%02x", $0) }.joined()
        DispatchQueue.main.async {
            MainActor.assumeIsolatedCompat {
                self.token = hex
                self.lastUploaded = nil
                self.uploadIfNeeded()
            }
        }
    }

    func pushRegistry(_ registry: PKPushRegistry, didInvalidatePushTokenFor type: PKPushType) {
        DispatchQueue.main.async {
            MainActor.assumeIsolatedCompat {
                self.token = nil
                self.lastUploaded = nil
            }
        }
    }

    func pushRegistry(_ registry: PKPushRegistry, didReceiveIncomingPushWith payload: PKPushPayload,
                      for type: PKPushType, completion: @escaping () -> Void) {
        let body = payload.dictionaryPayload as? [String: Any]
        let room = (body?["tether"] as? [String: Any])?["room"] as? String ?? ""
        guard !room.isEmpty else {
            completion()
            return
        }
        Task { @MainActor in
            AppModel.shared.handleVoipPush(room: room)
            // The push only wakes us: wait a moment for the end-to-end encrypted call.state so CallKit
            // reports the real call, as Apple's VoIP push rules require (never a made-up call).
            let deadline = Date().addingTimeInterval(2.5)
            while Date() < deadline && AppModel.shared.activeCalls.isEmpty {
                try? await Task.sleep(for: .milliseconds(100))
            }
            completion()
        }
    }
}

@main
struct TetherApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            // As the unit tests' host the app shows nothing: the tests drive the model, not the screens.
            if AppModel.runningTests { Color.clear } else { content }
        }
    }

    private var content: some View {
        RootView()
            .environment(\.appModel, AppModel.shared)
            .environment(\.router, Router.shared)
            .onOpenURL { Router.shared.open(url: $0) }
            .onContinueUserActivity("INStartCallIntent") { Router.shared.continueActivity($0) }
            .onContinueUserActivity("INStartAudioCallIntent") { Router.shared.continueActivity($0) }
            .onChangeCompat(of: phase) { p in
                AppModel.shared.appActive = p == .active
                if p == .active {
                    let m = AppModel.shared
                    m.calls.checkCallKit()
                    m.requestSync()
                    Microphone.askIfNeeded(paired: m.isPaired, foreground: true)
                    // Coming back to the app during a call opens the call screen, like the Phone app.
                    if let c = m.callScreen, c.state != "ended", c.state != "ringing" {
                        m.callScreenDismissed = false
                        m.showCallScreen = true
                    }
                }
            }
    }
}
