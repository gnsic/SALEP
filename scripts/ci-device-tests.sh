#!/usr/bin/env bash
# Everything CI runs on an emulator. Usage: scripts/with-emulator.sh <image> scripts/ci-device-tests.sh
set -euo pipefail
cd "$(dirname "$0")/.."

results=app/build/outputs/androidTest-results/connected
rm -rf "$results"
failed=0

# Android is busy for a while after it starts. A slowed-down decoder would then hardly run at all.
for _ in $(seq 40); do
  load="$(adb shell cat /proc/loadavg | cut -d ' ' -f 1)"
  [ "${load%.*}" -lt 3 ] && break
  sleep 5
done
echo "Load when the tests start: $load"

# Android's own decoders announce some pictures before they have finished writing them. With the
# lowest priority, that takes long enough for the tests to notice if the app does not wait.
# shellcheck disable=SC2016
slow='while sleep 0.3; do
  for task in $(ls /proc/$(pidof media.swcodec)/task); do renice -n 19 -p $task; done
done'
adb shell "su 0 sh -c '$slow'" > /dev/null 2>&1 &
slowing=$!
sleep 5
# shellcheck disable=SC2016
nice="$(adb shell 'su 0 cut -d " " -f 19 /proc/$(pidof media.swcodec)/stat' | tr -d '\r')"
[ "$nice" = 19 ] || { echo "The decoder is not slowed down: its priority is '$nice'" >&2; exit 1; }

# TEMPORARY: the new test must fail without the fix.
if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 30 ]; then
  ./gradlew installDebug installDebugAndroidTest > /dev/null
  E=io.github.gnsic.salep.media.ExactFrameTest
  run() {
    echo "ROUND $1"
    timeout 200 adb shell am instrument -w $2 -e class "$3" io.github.gnsic.salep.test/androidx.test.runner.AndroidJUnitRunner > round.txt || echo "cut off"
    grep -E '^(OK|FAILURES|Tests run|Time|[0-9]+\) )|shortMsg|AssertionError' round.txt | sort -u | cut -c1-6000 || true
  }
  for n in 1 2 3; do
    run "old, $n" "-e old yes" $E#aPictureIsFinishedBeforeItIsShown
    run "new, $n" "" $E#aPictureIsFinishedBeforeItIsShown
  done
  rm -f round.txt
fi

# A failure is remembered, so that one run shows everything that is wrong.
./gradlew connectedDebugAndroidTest || failed=1
kill "$slowing"
adb shell "su 0 pkill -f 'sleep 0.3'" || true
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
