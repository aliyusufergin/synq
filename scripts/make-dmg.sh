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
"$venv/bin/dmgbuild" -s scripts/dmg-settings.py -D app=apple/build/synq.app -D bg="$tmp/bg.tiff" -D format=UDRW "synq $version" "$tmp/rw.dmg"
# macOS 26.2's Finder shows no background when the .DS_Store also holds a bookmark to it (pBBk);
# dmgbuild 1.6.7 stops writing it, but needs Python 3.10+. Drop it here, then compress.
mkdir "$tmp/mnt"
hdiutil attach -quiet -nobrowse -noautoopen -mountpoint "$tmp/mnt" "$tmp/rw.dmg"
"$venv/bin/python" - "$tmp/mnt/.DS_Store" <<'PY'
import sys
from ds_store import DSStore
with DSStore.open(sys.argv[1], "r+") as d:
    entries = [e for e in d if e.filename == "." and e.code == b"pBBk"]
    for e in entries:
        d.delete(e.filename, e.code)
PY
hdiutil detach -quiet "$tmp/mnt"
hdiutil convert -quiet "$tmp/rw.dmg" -format UDZO -o "$dmg"
echo "Built $dmg"

# Sparkle feed for this release (attached to the GitHub release next to the .dmg; the app reads
# releases/latest/download/appcast.xml). Signed with the EdDSA key in the login keychain
# (account "synq"; generate_keys -x <file> --account synq exports a backup).
# SYNQ_DOWNLOAD_BASE overrides where the .dmg is downloaded from (for testing an update locally).
build="$(/usr/libexec/PlistBuddy -c 'Print CFBundleVersion' apple/SynqMac/Info.plist)"
sparkle=apple/SynqKit/.build/artifacts/sparkle/Sparkle/bin
sig="$("$sparkle/sign_update" --account synq "$dmg")"  # sparkle:edSignature="…" length="…"
base="${SYNQ_DOWNLOAD_BASE:-https://github.com/aliyusufergin/synq/releases/download/v$version}"
cat > apple/build/appcast.xml <<XML
<?xml version="1.0" encoding="utf-8"?>
<rss version="2.0" xmlns:sparkle="http://www.andymatuschak.org/xml-namespaces/sparkle">
  <channel>
    <title>synq</title>
    <item>
      <title>synq $version</title>
      <pubDate>$(LC_ALL=C date -u "+%a, %d %b %Y %H:%M:%S +0000")</pubDate>
      <sparkle:version>$build</sparkle:version>
      <sparkle:shortVersionString>$version</sparkle:shortVersionString>
      <sparkle:minimumSystemVersion>26.0</sparkle:minimumSystemVersion>
      <sparkle:fullReleaseNotesLink>https://github.com/aliyusufergin/synq/releases/tag/v$version</sparkle:fullReleaseNotesLink>
      <enclosure url="$base/synq-$version.dmg" type="application/octet-stream" $sig/>
    </item>
  </channel>
</rss>
XML
echo "Built apple/build/appcast.xml"
