#!/bin/sh
# Builds a release synq.app for Apple silicon and Intel, signed like build-mac.sh, and packs it
# into apple/build/synq-<version>.dmg: a small window with synq, a link to /Applications and an
# arrow between them. Not notarized: on first open macOS asks the user to allow it in System
# Settings > Privacy & Security (see the README). Needs dmgbuild, installed on first run into
# apple/build/.venv (not committed).
set -eu
cd "$(dirname "$0")/.."
CONFIG=release UNIVERSAL=1 scripts/build-mac.sh
version="$(/usr/libexec/PlistBuddy -c 'Print CFBundleShortVersionString' apple/SynqMac/Info.plist)"

venv=apple/build/.venv
[ -x "$venv/bin/dmgbuild" ] || { python3 -m venv "$venv" && "$venv/bin/pip" install -q dmgbuild; }

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
python3 art/dmg-background.py
swiftc -O art/render.swift -o "$tmp/render"
"$tmp/render" art/dmg-background.svg "$tmp/bg.png" 600 380
"$tmp/render" art/dmg-background.svg "$tmp/bg@2x.png" 1200 760
tiffutil -cathidpicheck "$tmp/bg.png" "$tmp/bg@2x.png" -out "$tmp/bg.tiff" 2>/dev/null

dmg="apple/build/synq-$version.dmg"
rm -f "$dmg"
"$venv/bin/dmgbuild" -s scripts/dmg-settings.py -D app=apple/build/synq.app -D bg="$tmp/bg.tiff" "synq $version" "$dmg"
echo "Built $dmg"
