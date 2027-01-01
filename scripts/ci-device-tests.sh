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
adb root || true; sleep 5; adb wait-for-device; adb shell 'id -u; pidof media.swcodec'
slow='while :; do for t in $(ls /proc/$(pidof media.swcodec)/task); do renice -n 19 -p $t; done; sleep 0.3; done'
round() { # busy loops, whether the decoder is slowed down, seconds, tests, other arguments
  echo "ROUND with $1 busy loops, slow decoder: $2, $4 ${5:-}"
  adb logcat -c
  local hogs=()
  for _ in $(seq "$1"); do adb shell "timeout $(($3 + 10)) sh -c 'while :; do :; done'" > /dev/null 2>&1 & hogs+=($!); done
  if [ "$2" = yes ]; then adb shell "timeout $(($3 + 10)) sh -c '$slow'" > /dev/null 2>&1 & hogs+=($!); fi
  sleep 2
  # shellcheck disable=SC2086
  timeout "$3" adb shell am instrument -w ${5:-} -e class "$4" $R > round.txt || echo "cut off"
  grep -E '^(OK|FAILURES|Tests run|Time|[0-9]+\) )|shortMsg|AssertionError|Exception' round.txt | cut -c1-600 || true
  adb shell 'pkill -f "while :"' || true
  for hog in "${hogs[@]}"; do kill "$hog" 2> /dev/null || true; done
  adb logcat -d -s SalepTest:I | grep -o 'SalepTest: .*' | grep -vE 'no decoder|sound starts' || true
}
exact=$P.media.PreviewTest,$P.media.ExactFrameTest
settle
round 0 yes 250 $P.media.ProbeTest#ends
round 4 yes 250 $P.media.ProbeTest#ends
round 8 no 330 $exact "-e old yes"
round 8 no 330 $exact
round 8 no 330 $exact "-e old yes"
round 8 no 330 $exact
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
