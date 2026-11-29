<p align="center"><img src="fastlane/metadata/android/en-US/images/icon.png" width="96" alt="synq icon"></p>

# synq

A small Android ↔ macOS companion. Your phone and your Mac talk directly over your own
network: no accounts, no cloud, no server of ours.

- **Files, links and text** both ways. Files land in Downloads; links open on the Mac or arrive
  as a tappable notification on the phone; text goes to the other side's clipboard.
- **Clipboard.** Text you copy on the Mac is on the phone a second later. On the phone, one tap
  sends the clipboard to the Mac.
- **Phone notifications on the Mac**, in Notification Center. Close one on the Mac and it goes
  away on the phone too (and the other way round). Choose which apps show.
- **Phone battery** in the Mac's menu bar.
- **Ring the phone** from the Mac, even when it is on silent.

<p align="center">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/1.png" width="200" alt="Connected, on the local network">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/2.png" width="200" alt="Settings, light theme">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/3.png" width="200" alt="Not paired yet">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/4.png" width="200" alt="Confirming the Mac when pairing">
</p>

Status: works on the author's devices (realme GT 2 Pro, Android 15; macOS 26). Early.

## Install

- **Mac:** download `synq-<version>.dmg` from
  [Releases](https://github.com/aliyusufergin/synq/releases), open it and drag synq to
  Applications. It is signed but not notarized, so the first time macOS refuses to open it: open
  **System Settings → Privacy & Security**, scroll down to the message about synq and click
  **Open Anyway**. Requires macOS 26 or later (Apple silicon or Intel).
- **Android:** download `synq-<version>.apk` from the same release and open it on the phone
  (allow installing from your browser or file manager when asked). Android 10 or later. Its
  signing key's SHA-256 is
  `ac56db4378215d1974e3b501d9c37f31330601a6ab88dce66fddb991743d646c`. A synq you built yourself
  is signed with a different key, so uninstall it first (and pair again).

## Security

- Every connection is TLS 1.3 with authentication on both sides. Each device has its own key;
  pairing exchanges the keys' fingerprints through a QR code shown on the Mac, and from then on
  each side accepts only that key.
- Pairing is possible only while the Mac shows the QR code (it closes after 3 minutes).
- A device that is not paired cannot send, read or change anything.
- Network discovery (Bonjour) only helps find the Mac's address; it grants nothing.
- Received file names cannot leave the Downloads folder or replace an existing file.
- Nothing is logged about the contents of the clipboard, notifications or files.
- The phone never reads the clipboard in the background. Android allows that only to the app on
  screen, so sending from the phone always takes a tap.

The protocol is documented in [`protocol/PROTOCOL.md`](protocol/PROTOCOL.md), with test vectors
in `protocol/vectors/`, so another platform can implement it from the document alone.

## Requirements

- Mac with macOS 26 or later, Xcode (Swift 6.2+), and an **Apple Development** signing
  certificate: add your Apple ID in Xcode → Settings → Accounts. (Ad-hoc signing makes macOS
  forget synq's permissions.)
- Android 10 or later. To build: JDK 21 and the Android SDK (platform 37, build tools 37), with
  `sdk.dir` in `android/local.properties`.
- Both devices on the same network, or connected through your own VPN (see below).

## Build and install yourself

```sh
scripts/test.sh                       # all tests; also builds the Android APK
scripts/build-mac.sh                  # builds and signs apple/build/synq.app
open apple/build/synq.app

adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

`scripts/make-dmg.sh` builds the release `.dmg` (Apple silicon and Intel) into `apple/build/`.
`scripts/make-apk.sh` builds the release APK and signs it with the release key (the maintainer's;
see the script).

synq appears in the Mac's menu bar as a phone icon. It turns on **Open at Login** the first time
it runs (switch it off in its menu). Opened straight from the `.dmg`, it asks you to move it to
Applications first and doesn't add a login item.

## Pair

1. On the Mac: synq menu → **Pair a Phone…**. A QR code appears.
2. On the phone: open synq → **Scan pairing code**, and confirm the Mac's name.

Both sides show "connected". From then on they find each other by themselves, also after a
restart (once the phone has been unlocked).

The pairing window also shows the Mac's key in groups of four; the phone's confirmation shows
the same key. To unpair, use **Unpair** on either side (phone: Settings tab; Mac: menu →
**Paired Phones**). If the two are connected at that moment, the other side forgets the pairing
too. Otherwise it keeps the pairing and keeps trying to connect (it is refused): unpair it there
as well. A phone that unpaired while the Mac couldn't be told can simply pair again.

## Phone settings

The synq screen on the phone lists what is still missing:

- **Notification access**, to mirror notifications. If the switch is greyed out (apps installed
  outside an app store), open synq's app settings, tap ⋮ → **Allow restricted settings**, then
  try again.
- **Run in the background** (battery optimization exemption), so the connection survives with
  the screen off.
- **Stop <brand> from closing synq**: some phone makers stop background apps on their own. synq
  can't read this setting, so the Setup item shows the steps (for realme, OPPO, OnePlus, Xiaomi
  and Samsung; for realme: synq's app settings → Battery usage → **Allow background activity**,
  and **Allow auto launch** if present), a link to [Don't Kill My App](https://dontkillmyapp.com)
  for your brand, and **Done** to mark it once you've checked. On other brands it is optional.

synq keeps one connection open with very little traffic: the Mac checks it every 5 minutes, the
phone only answers.

## Use

On the Mac, everything is in the menu bar menu:

- **Ring Phone** (and **Stop Ringing**). The phone rings at full alarm volume for 30 s and
  restores its volume afterwards; stop it from the notification on the phone too.
- **Send File…**: several files are sent one after another.
- **Send Clipboard**: sends what is on the Mac's clipboard (a link shows up as a notification
  on the phone).
- **Send Copied Text to Phone**: automatic clipboard sync, on by default.
- **Phone Notifications**: on/off, and per app.

On the phone:

- **Pause** on the status card: synq stops connecting and its notification goes away until you
  tap **Resume** (also across restarts).
- **Share → synq: send to Mac** from any app: files, links (opened on the Mac) and text.
- **Quick Settings tile "Send clipboard"**: add it with the pencil in Quick Settings; one tap
  puts the phone's clipboard on the Mac's.
- **Send to Mac** in the text-selection menu (apps that use Android's standard selection menu).
- **Hide text from the Mac from the keyboard's suggestions**: marks text from the Mac as
  sensitive, so keyboards like Gboard don't suggest it or keep it in their history (Android 13+).

### Away from home (VPN)

synq never relays through anyone's server. To use it away from home, connect both devices to
your own VPN, such as Tailscale, and on the phone open Settings → **Mac address over VPN** and
enter the Mac's VPN IP (for Tailscale, its `100.x.y.z` address). If the VPN was on when you paired,
the Mac's VPN address was already in the QR code. The status card on the phone says whether the
connection runs **On your local network** or **Via your VPN**.

## Known limits

- **One-time codes**: Android 15 hides codes in notifications from apps with notification
  access, so they reach the Mac redacted. For personal use you can allow synq to see them:
  `adb shell appops set dev.synq.app RECEIVE_SENSITIVE_NOTIFICATIONS allow`.
- **Passwords copied in a browser** (e.g. from a password manager's browser extension) can't be
  told apart from other text, so they are sent to the phone. Password managers' desktop apps that
  mark copies as concealed are skipped. Such a password stays on the phone's clipboard until
  something else is copied (clearing the Mac's clipboard is not mirrored, since it could wipe a
  newer copy made on the phone). The phone setting **Hide text from the Mac from the keyboard's
  suggestions** keeps keyboards from storing it.
- The phone's battery level may lag up to about 5 minutes while the phone is in deep sleep.
- If the phone disappears without a word (out of range, switched off), the Mac may show it as
  connected for up to about 6 minutes; sends then report that they failed.
- After the Mac restarts while the phone sleeps, the phone reconnects when its screen turns on
  or within about 10–15 minutes.
- Notifications come with the app's name and text, not its icon or actions; replying from the
  Mac is not supported.

## Troubleshooting

- Phone: `adb shell run-as dev.synq.app cat files/events.log` (connection events only).
- Mac: `/usr/bin/log show --last 1h --predicate 'subsystem == "dev.synq.mac"'`.

## Layout

- `protocol/PROTOCOL.md`: the wire protocol, the contract between implementations.
  `protocol/vectors/`: test vectors every implementation must pass; regenerate with
  `python3 protocol/tools/gen_vectors.py` (also a reference implementation).
- `apple/SynqKit`: Swift package. `SynqProtocol` (protocol), `SynqHost` (the Mac's server),
  `SynqMac` (the menu bar app), `synq-testhost` (a headless host for the interop tests).
- `android/`: Gradle project. `:protocol` (Kotlin protocol, pure JVM), `:link` (connection,
  pairing, file transfer; tested against the Swift host), `:app` (the Android app).

## License

MIT, see [LICENSE](LICENSE). QR scanning uses [ZXing](https://github.com/zxing/zxing) core
(Apache 2.0). The Android app bundles the fonts [Inter Tight](https://github.com/rsms/inter-tight)
and [JetBrains Mono](https://github.com/JetBrains/JetBrainsMono) (SIL Open Font License 1.1; the
licences sit next to the fonts in `android/app/src/main/assets/fonts`).
