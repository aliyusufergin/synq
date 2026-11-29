#!/bin/sh
# Builds the release APK and signs it with synq's release key into
# android/app/build/synq-<version>.apk, the file attached to GitHub Releases.
# The key lives outside the repo (SYNQ_KEYSTORE, default ~/.config/synq/release.jks, alias "synq")
# and its password in the login keychain (service "synq-release-key"). Keep a backup of both:
# without this key, new releases can't update phones that installed an earlier one.
# F-Droid builds the same release target unsigned (see the fdroiddata recipe).
set -eu
cd "$(dirname "$0")/.."
ks="${SYNQ_KEYSTORE:-$HOME/.config/synq/release.jks}"
[ -f "$ks" ] || { echo "no release key at $ks" >&2; exit 1; }
sdk="$(sed -n 's/^sdk.dir=//p' android/local.properties)"
bt="$(ls -d "$sdk"/build-tools/* | sort -V | tail -1)"

(cd android && ./gradlew -q :app:assembleRelease)
version="$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' android/app/build.gradle.kts)"
out="android/app/build/synq-$version.apk"
rm -f "$out"
SYNQ_KEY_PASS="$(security find-generic-password -s synq-release-key -a synq -w)" \
  "$bt/apksigner" sign --ks "$ks" --ks-key-alias synq --ks-pass env:SYNQ_KEY_PASS \
  --out "$out" android/app/build/outputs/apk/release/app-release-unsigned.apk
"$bt/apksigner" verify --print-certs "$out" | grep -E "V3.0 Signer: certificate (DN|SHA-256)"
echo "$out"
