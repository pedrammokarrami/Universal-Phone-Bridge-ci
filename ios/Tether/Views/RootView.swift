import Perception
import SwiftUI
import TetherCore

struct RootView: View {
    @Environment(\.appModel) private var model
    @Environment(\.router) private var router

    private enum PendingAlert: Identifiable {
        case dial(Router.DialRequest)
        case pair(Router.PairRequest)
        var id: UUID {
            switch self {
            case .dial(let r): r.id
            case .pair(let r): r.id
            }
        }
    }

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        @Perception.Bindable var router = router
        @Perception.Bindable var model = model
        let hasCall = model.callScreen != nil
        let showCall = model.showCallScreen && hasCall
        let showUssd = model.showUssd   // read here, like showCall: the sheet follows it
        let pairReq = router.pairRequest
        let dialReq = router.dialRequest
        let pendingAlert: PendingAlert? = pairReq.map(PendingAlert.pair) ?? dialReq.map(PendingAlert.dial)
        VStack(spacing: 0) {
            ReturnToCallBanner()
            RemoteCallBanner()
            if model.isPaired || router.tab != .link { StatusStrip() }
            TabView(selection: $router.tab) {
                RecentsView()
                    .tabItem { Label("Recents", systemImage: "clock") }
                    .badge(model.missedCount)
                    .tag(Router.Tab.recents)
                ContactsView()
                    .tabItem { Label("Contacts", systemImage: "person.crop.circle") }
                    .tag(Router.Tab.contacts)
                KeypadView()
                    .tabItem { Label("Keypad", systemImage: "circle.grid.3x3.fill") }
                    .tag(Router.Tab.keypad)
                MessagesView()
                    .tabItem { Label("Messages", systemImage: "message") }
                    .badge(model.unreadTotal)
                    .tag(Router.Tab.messages)
                LinkView()
                    .tabItem { Label("Link", systemImage: "antenna.radiowaves.left.and.right") }
                    .tag(Router.Tab.link)
            }
        }
        .overlay(alignment: .bottom) {
            if let err = model.lastError {
                Text(err)
                    .font(.footnote)
                    .padding(.horizontal, 14).padding(.vertical, 10)
                    .background(.thinMaterial, in: Capsule())
                    .padding(.bottom, 64)
                    .onTapGesture { model.lastError = nil }
                    .transition(.move(edge: .bottom).combined(with: .opacity))
            }
        }
        .overlay(alignment: .bottom) {
            if let n = model.notice {
                Label(n, systemImage: "checkmark.circle.fill")
                    .font(.footnote.weight(.semibold))
                    .padding(.horizontal, 14).padding(.vertical, 10)
                    .background(.thinMaterial, in: Capsule())
                    .padding(.bottom, 64)
                    .transition(.move(edge: .bottom).combined(with: .opacity))
            }
        }
        .alert(item: Binding(
            get: { pendingAlert },
            set: { if $0 == nil { router.pairRequest = nil; router.dialRequest = nil } }
        )) { item in
            switch item {
            case .dial(let req):
                let linked = model.linkState.isConnected
                let who = model.name(for: req.number)
                return Alert(
                    title: Text("Call \(who ?? model.formatted(req.number))?"),
                    message: Text(linked
                        ? (who == nil ? "The call goes through your Android phone." : "\(model.formatted(req.number)) · through your Android phone.")
                        : "The Android phone is not connected. Keep it nearby and open the Link tab, then call from the Keypad."),
                    primaryButton: .default(Text(linked ? "Call" : "Show in Keypad")) {
                        if linked { model.call(req.number) } else { router.keypadNumber = req.number }
                    },
                    secondaryButton: .cancel { router.keypadNumber = req.number })
            case .pair(let req):
                let name = req.code.deviceName.isEmpty ? String(localized: "the Android phone") : req.code.deviceName
                return Alert(
                    title: Text("Pair with \(name)?"),
                    message: Text(model.isPaired
                        ? (req.remote == nil
                            ? "This replaces the current pairing and removes the synced data from this iPhone."
                            : "This replaces the current pairing and removes the synced data from this iPhone. Calls, texts, contacts and call history will come over the internet, end-to-end encrypted; the relay cannot read them.")
                        : (req.remote == nil
                            ? "Calls, texts, contacts and call history of that phone will come to this iPhone over Bluetooth."
                            : "Calls, texts, contacts and call history of that phone will come to this iPhone over the internet, end-to-end encrypted; the relay cannot read them.")),
                    primaryButton: .default(Text("Pair")) { model.pair(req.code, remote: req.remote) },
                    secondaryButton: .cancel())
            }
        }
        // First launch: nothing to show until paired, so start on the Link tab with the setup steps.
        .onAppear {
            if !model.isPaired && router.pairRequest == nil && router.dialRequest == nil { router.tab = .link }
            #if DEBUG
            // -TetherOpenURL <url>: open a link as if from outside (screenshots of the pairing question).
            let args = ProcessInfo.processInfo.arguments
            if let i = args.firstIndex(of: "-TetherOpenURL"), i + 1 < args.count, let u = URL(string: args[i + 1]) { router.open(url: u) }
            #endif
        }
        .animation(.default, value: model.lastError)
        .animation(.default, value: model.notice)
        .fullScreenCover(isPresented: Binding(get: { showCall },
                                              set: { model.showCallScreen = $0 })) {
            // Presented content does not always inherit environment objects: pass them explicitly.
            InCallView().environment(\.appModel, AppModel.shared).environment(\.router, Router.shared)
        }
        .sheet(isPresented: Binding(get: { showUssd }, set: { if !$0 { model.closeUssd() } })) {
            UssdSheet().environment(\.appModel, AppModel.shared)
        }
        .modifier(CallSimQuestion())
        .preferredColorScheme(.dark)
        .tint(Color("AccentColor"))
        .task {
            if !model.isPaired { router.tab = .link }
        }
    }
}

/// A call whose audio is on the other device (answered or dialed there): one tap moves it here.
struct RemoteCallBanner: View {
    @Environment(\.appModel) private var model

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        ForEach(model.remoteCalls, id: \.cid) { c in
            HStack(spacing: 8) {
                Image(systemName: "arrow.left.arrow.right")
                VStack(alignment: .leading, spacing: 1) {
                    Text(model.displayName(c.num)).font(.footnote.weight(.semibold)).lineLimit(1)
                    Text("On \(c.at ?? String(localized: "another device"))").font(.caption2).opacity(0.85)
                }
                Spacer()
                Button {
                    model.calls.take(c.cid)
                } label: {
                    Text("Move here").font(.footnote.weight(.semibold))
                        .padding(.horizontal, 12).padding(.vertical, 5)
                        .background(.white.opacity(0.22), in: Capsule())
                }
                .buttonStyle(.plain)
            }
            .foregroundStyle(.white)
            .padding(.horizontal, 14).padding(.vertical, 7)
            .background(Color.indigo)
        }
    }
}

/// Thin strip at the top: link state, battery and carrier of the Android phone.
struct StatusStrip: View {
    @Environment(\.appModel) private var model

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        HStack(spacing: 10) {
            Circle().fill(dotColor).frame(width: 8, height: 8)
            Text(stateText).font(.caption.weight(.semibold))
            Spacer(minLength: 4)
            if let s = model.status, model.linkState.isConnected || AppModel.demoMode {
                ForEach(s.sims) { sim in SimStatus(sim: sim, showName: s.sims.count > 1) }
                HStack(spacing: 2) {
                    Image(systemName: s.charging ? "battery.100.bolt" : batteryIcon(s.battery))
                    Text("\(s.battery)%").font(.caption2.monospacedDigit())
                }
                .foregroundStyle(s.battery <= 15 && !s.charging ? .red : .secondary)
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 6)
        .background(stripBackground)
    }

    private var dotColor: Color {
        switch model.linkState {
        case .connected: .green
        case .connecting, .handshaking: .orange
        case .searching: model.isPaired ? .orange : .gray
        default: model.isPaired ? .red : .gray
        }
    }

    private var stripBackground: Color {
        if model.isPaired, !model.linkState.isConnected, model.linkState != .searching {
            return Color.red.opacity(0.12)
        }
        return Color(.secondarySystemBackground)
    }

    private var stateText: LocalizedStringKey {
        switch model.linkState {
        case .connected: "Connected"
        case .connecting, .handshaking: "Connecting…"
        case .poweredOff: "Bluetooth is off"
        case .unauthorized: "Bluetooth not allowed"
        case .unpaired: "Not paired"
        case .searching: model.isPaired ? "Searching…" : "Not paired"
        }
    }

    private func batteryIcon(_ p: Int) -> String {
        switch p {
        case ..<13: "battery.0"
        case ..<38: "battery.25"
        case ..<63: "battery.50"
        case ..<88: "battery.75"
        default: "battery.100"
        }
    }
}

/// One SIM in the status strip: bars, network type (5G / LTE+ / H+ …), roaming, or "No service".
struct SimStatus: View {
    let sim: SimInfo
    var showName = true

    var body: some View {
        HStack(spacing: 3) {
            if showName { Text(sim.name).font(.caption2).lineLimit(1) }
            if sim.hasService {
                SignalBars(level: sim.signal)
                if let n = sim.net { Text(n).font(.caption2.weight(.semibold)) }
                if sim.roaming == true { Text("R").font(.caption2.weight(.bold)).foregroundStyle(.orange) }
            } else {
                Text(sim.service == "emergency" ? "SOS" : String(localized: "No service")).font(.caption2).foregroundStyle(.secondary)
            }
        }
        .accessibilityElement(children: .combine)
    }
}

struct SignalBars: View {
    let level: Int
    var body: some View {
        HStack(alignment: .bottom, spacing: 1) {
            ForEach(0..<4, id: \.self) { i in
                RoundedRectangle(cornerRadius: 1)
                    .fill(i < level ? Color.primary : Color.secondary.opacity(0.3))
                    .frame(width: 3, height: CGFloat(4 + i * 2))
            }
        }
        .accessibilityLabel(Text("Signal \(level) of 4"))
    }
}

struct Avatar: View {
    let name: String
    var photo: String? = nil
    var size: CGFloat = 40

    var body: some View {
        Group {
            if let photo, let data = Data(base64Encoded: photo), let img = UIImage(data: data) {
                Image(uiImage: img).resizable().scaledToFill()
            } else {
                ZStack {
                    LinearGradient(colors: [Color(red: 0.65, green: 0.67, blue: 0.72), Color(red: 0.52, green: 0.54, blue: 0.58)],   // theme: ok, Apple's contact-avatar grey
                                   startPoint: .top, endPoint: .bottom)
                    if let text = AvatarImage.initials(name) {
                        Text(text).font(.system(size: size * 0.42, weight: .medium)).foregroundStyle(.white)
                    } else {
                        Image(systemName: "person.fill").font(.system(size: size * 0.5)).foregroundStyle(.white)
                    }
                }
            }
        }
        .frame(width: size, height: size)
        .clipShape(Circle())
    }
}

/// SIM choice for a call or a conversation.
struct SimPicker: View {
    @Environment(\.appModel) private var model
    @Binding var sub: Int?

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        if model.sims.count > 1 {
            Menu {
                ForEach(model.sims) { sim in
                    Button {
                        sub = sim.sub
                    } label: {
                        Label("\(sim.name) · \(sim.carrier)", systemImage: sub == sim.sub ? "checkmark" : "simcard")
                    }
                }
                .onAppear { hideKeyboard() }   // the menu must not open under / over the keyboard
            } label: {
                HStack(spacing: 4) {
                    Image(systemName: "simcard")
                    Text(label).font(.caption.weight(.medium))
                }
                .padding(.horizontal, 10).padding(.vertical, 6)
                .background(Color(.tertiarySystemFill), in: Capsule())
            }
            .accessibilityIdentifier("sim.picker")
        }
    }

    private var label: String {
        guard let sim = model.sims.first(where: { $0.sub == sub }) else { return String(localized: "SIM") }
        return sim.name.isEmpty ? "SIM \(sim.slot + 1)" : sim.name
    }
}

extension Date {
    init(millis: Int64) { self.init(timeIntervalSince1970: Double(millis) / 1000) }
}

func shortTime(_ ms: Int64) -> String {
    let d = Date(millis: ms)
    if Calendar.current.isDateInToday(d) { return d.formatted(date: .omitted, time: .shortened) }
    if Calendar.current.isDateInYesterday(d) { return String(localized: "Yesterday") }
    return d.formatted(.dateTime.day().month(.abbreviated))
}


/// Puts the keyboard away (before a menu, sheet or dialog opens over a text field).
@MainActor func hideKeyboard() {
    UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
}

extension View {
    /// A "Done" button above number / phone pads, which have no return key to close them.
    func keyboardDoneButton() -> some View {
        toolbar {
            ToolbarItemGroup(placement: .keyboard) {
                Spacer()
                Button("Done") { hideKeyboard() }.fontWeight(.semibold)
            }
        }
    }
}
