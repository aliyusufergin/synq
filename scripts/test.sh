#!/bin/sh
# Runs both protocol implementations against protocol/vectors, the Kotlin client against the
# Swift host over real TLS on localhost, and builds the Android app.
set -eu
cd "$(dirname "$0")/.."
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21}"

echo "== Swift (apple/SynqKit)"
(cd apple/SynqKit && swift test 2>&1 | grep -E "✘|Test run with")
(cd apple/SynqKit && swift build --product synq-testhost 2>&1 | grep -E "error|warning: " || true)
testhost="$(cd apple/SynqKit && swift build --show-bin-path)/synq-testhost"

echo "== Kotlin (android/protocol, android/link + interop with the Swift host) + Android app build"
(cd android && ./gradlew --console=plain -q :protocol:test :link:test -Psynq.testhost="$testhost" :app:assembleDebug)
for m in protocol link; do
  printf '%s: ' "$m"
  cat android/$m/build/test-results/test/*.xml | grep -o 'tests="[0-9]*" skipped="[0-9]*" failures="[0-9]*" errors="[0-9]*"' |
    awk -F'"' '{t+=$2; s+=$4; f+=$6; e+=$8} END {print t" tests, "s" skipped, "f" failures, "e" errors"}'
done
