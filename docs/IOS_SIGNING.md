# iOS build, signing, archive and TestFlight

Three levels, depending on what secrets exist:

1. **Simulator build** — no signing at all, runs in CI on every push (`remote.yml`, `Apple app build and remote
   pairing tests`). This is the only iOS build that runs automatically.
2. **Unsigned IPA** — no signing, packaged for sideloading with your own Apple ID (SideStore, AltStore,
   Sideloadly); built on every push (`remote.yml` or `remote-rc.yml`, `Apple unsigned IPA (sideload)`).
3. **Signed archive and TestFlight upload** — needs the owner's Apple Developer team, Distribution certificate,
   provisioning profile and an App Store Connect API key; built only by hand by
   `.github/workflows/ios-signed.yml` (`Actions › Signed iOS archive (TestFlight) › Run workflow`).

No certificate, profile, team or key is invented in this repository. Without the secrets, the signed workflow
stops and names the missing ones; it never falls back to a fake signature.

## 1. Simulator build

```sh
cd ios
xcodegen generate
xcodebuild -project Tether.xcodeproj -scheme Tether -configuration Debug \
  -destination 'generic/platform=iOS Simulator' -derivedDataPath build-ci \
  -skipMacroValidation CODE_SIGNING_ALLOWED=NO build
```

The CI job also runs the pairing model tests (`RemotePairingModelTests`) on a simulator it creates.

## 2. Unsigned IPA (sideload)

The release build is `xcodebuild -configuration Release -destination 'generic/platform=iOS' CODE_SIGNING_ALLOWED=NO`,
then packaged as `Tether-remote-<sha>-unsigned.ipa` with `WebRTC.framework` inside the app. Install it with a
sideloading tool and your own Apple ID. A store-signed IPA needs the steps below.

## 3. Signed archive and TestFlight

`ios/ExportOptions.plist` is the export template; the workflow fills `__APPLE_TEAM_ID__`, `__APPLE_BUNDLE_ID__`
and `__PROFILE_NAME__`.

### Secrets to add (repository › Settings › Secrets and variables › Actions)

| Secret | What it is |
| --- | --- |
| `IOS_TEAM_ID` | Apple Developer team id (Membership details) |
| `IOS_BUNDLE_ID` | the app's bundle id, the same one the provisioning profile is for |
| `IOS_SIGNING_CERT_P12` | base64 of the Apple **Distribution** certificate + private key exported as `.p12` (`base64 -i Certificates.p12`) |
| `IOS_SIGNING_CERT_PASSWORD` | the `.p12` export password |
| `IOS_PROVISIONING_PROFILE` | base64 of the App Store provisioning profile (`.mobileprovision`) for `IOS_BUNDLE_ID` |
| `APP_STORE_CONNECT_KEY_ID` | App Store Connect API key id (Users and Access › Integrations › App Store Connect API) |
| `APP_STORE_CONNECT_ISSUER_ID` | App Store Connect API issuer id |
| `APP_STORE_CONNECT_KEY` | base64 of `AuthKey_<KEY_ID>.p8` (the API key downloaded once) |

The App Store Connect secrets are needed only for the upload step; without them the signed IPA is still built
and uploaded as a workflow artifact (the upload step says which secret is missing).

### What the workflow does

1. Requires every signing secret and names the missing ones.
2. Creates a temporary keychain, imports the `.p12` and allows `codesign` to use it, installs the provisioning
   profile in `~/Library/MobileDevice/Provisioning Profiles/<UUID>.mobileprovision`, reads its `Name`.
3. Writes `ios/Config/Local.xcconfig` with `TETHER_TEAM_ID` and `TETHER_BUNDLE_ID`, runs `xcodegen generate`.
4. Resolves packages, archives Release for `generic/platform=iOS` with `CODE_SIGN_STYLE=Automatic`,
   `DEVELOPMENT_TEAM`, `PRODUCT_BUNDLE_IDENTIFIER` and `-allowProvisioningUpdates`.
5. Exports the IPA with `ios/ExportOptions.plist` (`method=app-store-connect`) into `build-export/`.
6. Uploads `dist/Tether-signed-<sha>.ipa` (plus its SHA-256) to TestFlight with `xcrun altool --upload-app
   --type ios --apiKey … --apiIssuer …`.
7. Uploads `dist/` as the artifact `ios-signed-<sha>`.

The certificate and profile must match: a Distribution certificate and an App Store profile for `IOS_BUNDLE_ID`.
The app's PushKit/background modes are already in `ios/Tether/Resources/Info.plist` (`voip` background mode);
the APNs key for the server's wake push is separate ([docs/APNS_SETUP.md](APNS_SETUP.md)).

### Local signed archive (no CI)

```sh
cd ios
cp Config/Local.xcconfig.example Config/Local.xcconfig   # set TETHER_TEAM_ID and TETHER_BUNDLE_ID
xcodegen generate
xcodebuild -resolvePackageDependencies -project Tether.xcodeproj -scheme Tether
xcodebuild archive -project Tether.xcodeproj -scheme Tether -configuration Release \
  -destination 'generic/platform=iOS' -archivePath build/Tether.xcarchive \
  -skipMacroValidation CODE_SIGN_STYLE=Automatic -allowProvisioningUpdates
# fill ios/ExportOptions.plist (team id, bundle id, profile name) and export:
xcodebuild -exportArchive -archivePath build/Tether.xcarchive \
  -exportOptionsPlist ExportOptions.plist -exportPath build/export
```

Then upload `build/export/Tether.ipa` with Xcode Organizer or `xcrun altool --upload-app`.

## What is verified here and what is not

- Verified on every push: simulator build (Debug), unsigned Release build and unsigned IPA packaging,
  `WebRTC.framework` inside the app, the pairing model tests.
- Not verified here: any signed build, archive with the owner's team/profile, TestFlight upload or device
  install/run. All of those are **BLOCKED** until the secrets above and an Apple device/account are provided.
