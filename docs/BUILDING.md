# Building synq

## Requirements

- Mac with macOS 26 or later, Xcode (Swift 6.2+), and an **Apple Development** signing
  certificate: add your Apple ID in Xcode → Settings → Accounts. (Ad-hoc signing makes macOS
  forget synq's permissions.)
- Android 10 or later. To build: JDK 21 and the Android SDK (platform 37, build tools 37), with
  `sdk.dir` in `android/local.properties`.
- Both devices on the same network, or connected through your own VPN (see the README).

## Build and install

```sh
scripts/test.sh                       # all tests; also builds the Android APK
scripts/build-mac.sh                  # builds and signs apple/build/synq.app
open apple/build/synq.app

adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

`scripts/make-dmg.sh` builds the release `.dmg` (Apple silicon and Intel) into `apple/build/`.
`scripts/make-apk.sh` builds the release APK and signs it with the release key (the maintainer's;
see the script).

## Layout

- `protocol/PROTOCOL.md`: the wire protocol, the contract between implementations.
  `protocol/vectors/`: test vectors every implementation must pass; regenerate with
  `python3 protocol/tools/gen_vectors.py` (also a reference implementation).
- `apple/SynqKit`: Swift package. `SynqProtocol` (protocol), `SynqHost` (the Mac's server),
  `SynqMac` (the menu bar app), `synq-testhost` (a headless host for the interop tests).
- `android/`: Gradle project. `:protocol` (Kotlin protocol, pure JVM), `:link` (connection,
  pairing, file transfer; tested against the Swift host), `:app` (the Android app).

