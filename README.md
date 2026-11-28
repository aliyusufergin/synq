# synq

Android ↔ macOS companion: files, links and text, clipboard, phone notifications on the Mac,
phone battery in the menu bar, ring the phone. Local network only, no accounts, no cloud.
End-to-end encrypted with TLS 1.3 and keys pinned at QR pairing.

Status: early development.

## Layout

- `protocol/PROTOCOL.md`: the wire protocol. The contract between implementations.
- `protocol/vectors/`: test vectors every implementation must pass.
  Regenerate with `python3 protocol/tools/gen_vectors.py`.
- `apple/SynqKit`: Swift package with the protocol implementation (`SynqProtocol`).
- `android/`: Gradle project. `:protocol` is the Kotlin protocol implementation (pure JVM),
  `:app` is the Android app.

## Build and test

Requires Xcode (Swift 6.2+), JDK 21 and the Android SDK (platform 37, build-tools 37).

```sh
scripts/test.sh
```
