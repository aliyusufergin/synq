#!/bin/sh
# Runs both protocol implementations against protocol/vectors and builds the Android app.
set -eu
cd "$(dirname "$0")/.."
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21}"

echo "== Swift (apple/SynqKit)"
(cd apple/SynqKit && swift test 2>&1 | grep -E "✘|Test run with")

echo "== Kotlin (android/protocol) + Android app build"
(cd android && ./gradlew --console=plain -q :protocol:test :app:assembleDebug)
grep -ho 'tests="[0-9]*" skipped="[0-9]*" failures="[0-9]*" errors="[0-9]*"' \
  android/protocol/build/test-results/test/*.xml
