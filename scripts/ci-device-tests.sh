#!/usr/bin/env bash
# Everything CI runs on an emulator. Usage: scripts/with-emulator.sh <image> scripts/ci-device-tests.sh
set -euo pipefail
cd "$(dirname "$0")/.."

results=app/build/outputs/androidTest-results/connected
rm -rf "$results"
./gradlew connectedDebugAndroidTest
# Gradle also succeeds when it finds no tests, so check that these really ran.
for class in core.NativeCoreTest core.ProjectStoreTest \
  media.VideoEncodersTest media.VideoFileTest media.ExactFrameTest media.PreviewTest \
  media.IndexSpeedTest; do
  scripts/require-test.sh "$results" "io.github.gnsic.salep.$class"
done
echo "Measurements:"
adb logcat -d -s SalepTest:I | sed -n 's/.*SalepTest: //p'

scripts/smoke-test.py app/build/outputs/apk/smoke/app-smoke.apk app/build/screenshots
