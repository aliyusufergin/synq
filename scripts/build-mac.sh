#!/bin/sh
# Builds the Mac menu bar app into apple/build/synq.app and signs it with an
# "Apple Development" identity (a stable signature keeps macOS privacy permissions).
#   SYNQ_SIGN_IDENTITY  override the signing identity (name or SHA-1)
#   CONFIG              debug (default) or release
#   UNIVERSAL=1         build for Apple silicon and Intel (for the .dmg)
set -eu
cd "$(dirname "$0")/../apple"
config="${CONFIG:-debug}"
arch=""
[ "${UNIVERSAL:-}" = 1 ] && arch="--arch arm64 --arch x86_64"

bin="$(cd SynqKit && swift build -c "$config" $arch --show-bin-path)/SynqMac"
rm -f "$bin"  # so a failed build can't leave an old binary to package
(cd SynqKit && swift build -c "$config" $arch --product SynqMac 2>&1 | grep -E "error|warning: |Compiling|Build" || true)
[ -x "$bin" ] || { echo "build failed" >&2; exit 1; }

identity="${SYNQ_SIGN_IDENTITY:-$(security find-identity -v -p codesigning | awk -F'"' '/Apple Development/ {print $2; exit}')}"
[ -n "$identity" ] || { echo "No 'Apple Development' signing identity. Add your Apple ID in Xcode > Settings > Accounts." >&2; exit 1; }

app=build/synq.app
rm -rf "$app"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
cp SynqMac/Info.plist "$app/Contents/Info.plist"
cp "$bin" "$app/Contents/MacOS/synq"
cp SynqMac/synq.icns "$app/Contents/Resources/synq.icns"
# Sparkle (updates). synq isn't sandboxed, so Sparkle's XPC services aren't needed; its helpers
# are signed inside out with our identity before the app.
mkdir -p "$app/Contents/Frameworks"
ditto "$(dirname "$bin")/Sparkle.framework" "$app/Contents/Frameworks/Sparkle.framework"
fw="$app/Contents/Frameworks/Sparkle.framework"
rm -rf "$fw/Versions/B/XPCServices" "$fw/XPCServices"
sign() { codesign --force --options runtime --timestamp=none --sign "$identity" "$@"; }
sign "$fw/Versions/B/Autoupdate"
sign "$fw/Versions/B/Updater.app"
sign "$fw"
sign "$app"
codesign --verify --strict --deep "$app"
echo "Built $(pwd)/$app (signed: $identity)"
