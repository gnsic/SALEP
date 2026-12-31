#!/usr/bin/env bash
# Everything CI runs on an emulator. Usage: scripts/with-emulator.sh <image> scripts/ci-device-tests.sh
set -euo pipefail
cd "$(dirname "$0")/.."

./gradlew connectedDebugAndroidTest
scripts/smoke-test.sh app/build/outputs/apk/smoke/app-smoke.apk
