#!/bin/sh
# Renders the README banner and GitHub social preview (art/banner.py) to art/banner.png, 1280×640.
set -eu
cd "$(dirname "$0")/.."
python3 art/banner.py
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
swiftc -O art/render.swift -o "$tmp/render"
"$tmp/render" art/banner.svg art/banner.png 1280 640
echo "wrote art/banner.png"
