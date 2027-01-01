#!/usr/bin/env bash
# Everything CI runs on an emulator. Usage: scripts/with-emulator.sh <image> scripts/ci-device-tests.sh
set -euo pipefail
cd "$(dirname "$0")/.."

results=app/build/outputs/androidTest-results/connected
rm -rf "$results"
failed=0
# TEMPORARY: overloads the emulator, to find out which test failed once on Android 17.
./gradlew installDebug installDebugAndroidTest > /dev/null
P=io.github.gnsic.salep; R=$P.test/androidx.test.runner.AndroidJUnitRunner
adb shell nproc
settle() { for _ in $(seq 20); do [ "$(adb shell cat /proc/loadavg | cut -d. -f1)" -lt 4 ] && break; sleep 6; done; }
round() { # busy loops, test
  echo "ROUND with $1 busy loops: $2"
  adb logcat -c
  local hogs=()
  for _ in $(seq "$1"); do adb shell "timeout 260 sh -c 'while :; do :; done'" > /dev/null 2>&1 & hogs+=($!); done
  sleep 2
  timeout 250 adb shell am instrument -w -e class "$P.media.ProbeTest#$2" $R > round.txt || echo "cut off"
  grep -E '^(OK|FAILURES|Tests run|Time)|shortMsg|AssertionError|Exception' round.txt | sort -u | cut -c1-500 || true
  adb shell 'pkill -f "while :"' || true
  for hog in "${hogs[@]}"; do kill "$hog" 2> /dev/null || true; done
  adb logcat -d -s SalepTest:I | grep -o 'SalepTest: .*' || true
}
settle
for hogs in 0 4 8 16; do round $hogs ends; done
adb logcat -d -b crash -t 60 || true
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
