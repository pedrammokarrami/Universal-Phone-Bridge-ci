# Business plan — Universal Phone Bridge

## Product

Two apps and an optional relay:

- Android **SIM Gateway**: keep an Android phone with the SIM at home or in a bag;
  it stays the default phone app, sends/receives SMS and calls, and answers a
  paired iPhone.
- iPhone **Remote Client**: use the SIM phone's number from anywhere over the
  internet, with CallKit for incoming calls, the app's own SMS inbox (iOS does not
  allow injecting into Apple Messages), contacts, keypad and call history.
- **Local mode** stays exactly Tether's free, serverless Bluetooth mode (MIT).
- **Remote mode** adds an optional end-to-end encrypted relay: WebRTC/opaque
  TURN + WebSocket relay and PushKit wake. The server never stores SMS, contacts,
  call history or audio.

## Pricing (not implemented yet — no payment code in this version)

| Plan | Price (trial) | What it includes |
| --- | --- | --- |
| Local | Free forever | Bluetooth LE pairing, no server, no account. Tether's MIT app. |
| Remote Plus | **€2.99 / month** trial price | One Android gateway + one iPhone over the internet, remote SMS, remote calls with call audio, PushKit wake, TURN relay, room-secret rotation. |
| Pro | **€5.99 / month** trial price | Several Android gateways/rooms per account, priority TURN capacity, custom relay subdomain, longer room retention (planned), export of diagnostics. |
| Business | Contract | Hosted relay for an organisation, named relay region, SLA/support, audit export (planned). |

Prices are introductory and can change after the trial; existing subscriptions
keep their price for 12 months. Local mode is never charged and never requires
the relay. Carrier call/SMS charges remain separate: the relay never places a
call, sends an SMS or buys a carrier plan.

## Cost model (one small server)

- VPS 1–2 vCPU / 1–2 GB: about €5–12 per month.
- Domain + TLS: about €10 per year (Caddy certificates are free).
- TURN relay bandwidth is the real cost: a voice call is about 32–64 kbit/s each
  way (Opus), roughly 0.5–1 MB per minute; plan 3,000–10,000 minutes per month
  per 1 TB of transfer.
- APNs is free; Apple Developer Program is about $99/year (needed for PushKit and
  device signing, not for the relay itself).
- No database server: the signaling store is one small JSON file. No payment
  system yet, so no transaction fees until one is added.

## Unit economics

At €2.99/month with about 60% relay costs left over per heavy user (a 300-call
minute month is far less than 1 TB), break-even on a €10 VPS is roughly 6–10
paying users. Pro's extra gateways cost mostly TURN traffic, so its price keeps
a wider margin. Local users cost nothing.

## Go to market

- Start from Tether's own users (star history/community): remote mode is an
  addition, not a replacement; Local remains free and serverless.
- Publish the protocol and SDKs under MIT (same repository); the relay is the
  optional paid convenience.
- Distribution: GitHub Releases APK/IPA plus the App Store/Play later; no paid
  ads and no data selling.

## Risks and honesty

- Apple's VoIP push rules require every PushKit push to produce a CallKit call:
  if the wake push arrives and the call is gone, iOS may stop the app. Push is
  only sent for real incoming calls, never SMS or fake calls.
- Android vendors restrict background services and call-audio capture; Tether's
  compatibility table already reports per-device limits (call audio, mic mute,
  redirect modes). Remote mode inherits them.
- No payment implementation, no accounts and no multi-client-per-phone yet; the
  prices above are the intended trial plan, clearly marked as not implemented.
