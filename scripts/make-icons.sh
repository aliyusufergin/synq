#!/bin/sh
# Regenerates every icon from art/icon.py: the Android drawables, apple/SynqMac/synq.icns and
# the F-Droid listing icon (fastlane).
set -eu
cd "$(dirname "$0")/.."
python3 art/icon.py
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
swiftc -O art/render.swift -o "$tmp/render"
set="$tmp/synq.iconset"
mkdir "$set"
for s in 16 32 128 256 512; do
    "$tmp/render" art/icon.svg "$set/icon_${s}x${s}.png" "$s"
    "$tmp/render" art/icon.svg "$set/icon_${s}x${s}@2x.png" "$((s * 2))"
done
iconutil -c icns "$set" -o apple/SynqMac/synq.icns
"$tmp/render" art/icon.svg fastlane/metadata/android/en-US/images/icon.png 512
echo "wrote apple/SynqMac/synq.icns"
