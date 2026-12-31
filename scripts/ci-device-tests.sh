#!/usr/bin/env bash
# Everything CI runs on an emulator. Usage: scripts/with-emulator.sh <image> scripts/ci-device-tests.sh
set -euo pipefail
cd "$(dirname "$0")/.."

results=app/build/outputs/androidTest-results/connected
rm -rf "$results"
./gradlew connectedDebugAndroidTest
# Gradle also succeeds when it finds no tests, so check that the bridge test really ran.
scripts/require-test.sh "$results" io.github.gnsic.salep.core.NativeCoreTest

scripts/smoke-test.sh app/build/outputs/apk/smoke/app-smoke.apk
