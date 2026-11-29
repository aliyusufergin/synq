#!/bin/sh
# Builds a release synq.app for Apple silicon and Intel, signed like build-mac.sh, and packs it
# into apple/build/synq-<version>.dmg with a link to /Applications. Not notarized: on first open
# macOS asks the user to allow it in System Settings > Privacy & Security (see the README).
set -eu
cd "$(dirname "$0")/.."
CONFIG=release UNIVERSAL=1 scripts/build-mac.sh
version="$(/usr/libexec/PlistBuddy -c 'Print CFBundleShortVersionString' apple/SynqMac/Info.plist)"
stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT
cp -R apple/build/synq.app "$stage/"
ln -s /Applications "$stage/Applications"
dmg="apple/build/synq-$version.dmg"
rm -f "$dmg"
hdiutil create -quiet -volname "synq $version" -srcfolder "$stage" -format UDZO -fs HFS+ "$dmg"
echo "Built $dmg"
