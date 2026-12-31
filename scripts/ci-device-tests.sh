#!/usr/bin/env bash
# Everything CI runs on an emulator. Usage: scripts/with-emulator.sh <image> scripts/ci-device-tests.sh
set -euo pipefail
cd "$(dirname "$0")/.."

results=app/build/outputs/androidTest-results/connected
rm -rf "$results"
failed=0
# TEMPORARY: finds out why a test failed once on Android 17, and what 10-bit pictures look like.
./gradlew installDebug installDebugAndroidTest > /dev/null
P=io.github.gnsic.salep; R=$P.test/androidx.test.runner.AndroidJUnitRunner
probe() { adb shell am instrument -w -e class "$1" $R | grep -vE '^\s+at (org.junit|androidx|java\.|android\.app|jdk)' | cut -c1-400 | head -60; }
adb logcat -c
probe $P.media.ProbeTest || true
adb logcat -d -s SalepTest:I | grep -o 'SalepTest.*' || true
for round in 1 2 3 4 5 6; do
  echo "ROUND $round"
  adb logcat -c
  probe $P.media.PreviewTest,$P.media.ExactFrameTest,$P.media.VideoFileTest,$P.media.VideoEncodersTest,$P.core.ProjectStoreTest,$P.core.NativeCoreTest | tee round.txt
  if ! grep -q '^OK' round.txt; then
    adb logcat -d -b crash | tail -60
    adb logcat -d -v time | grep -E 'gnsic|Codec|CCodec|C2|Surface|BufferQueue|lowmem|ANR' | tail -150 | cut -c1-260
  fi
done
exit 1
# A failure is remembered, so that one run shows everything that is wrong.
./gradlew connectedDebugAndroidTest || failed=1
echo "Measurements:"
adb logcat -d -s SalepTest:I | sed -n 's/.*SalepTest: //p'
if [ "$failed" = 1 ]; then adb logcat -d -b crash -t 100; fi

# Gradle also succeeds when it finds no tests, so check that these really ran.
for class in core.NativeCoreTest core.ProjectStoreTest \
  media.VideoEncodersTest media.VideoFileTest media.ExactFrameTest media.PreviewTest \
  media.IndexSpeedTest; do
  scripts/require-test.sh "$results" "io.github.gnsic.salep.$class" || failed=1
done

scripts/smoke-test.py app/build/outputs/apk/smoke/app-smoke.apk app/build/screenshots || failed=1
exit "$failed"
