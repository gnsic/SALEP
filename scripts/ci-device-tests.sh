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
for hogs in 0 8 16 32 32; do
  echo "ROUND with $hogs busy loops"
  adb logcat -c
  for _ in $(seq "$hogs"); do adb shell 'timeout 400 sh -c "while :; do :; done"' > /dev/null 2>&1 & done
  sleep 2
  timeout 390 adb shell am instrument -w -r -e class $P.media.PreviewTest,$P.media.ExactFrameTest,$P.media.VideoFileTest,$P.core.ProjectStoreTest $R > round.txt || true
  adb shell 'uptime; pkill -f "while :"' || true
  wait
  adb logcat -d -v time -s TestRunner:I | grep -E 'started|finished|failed' | sed 's/.*TestRunner//' | cut -c1-140 | tail -4
  grep -E '^(OK|FAILURES|Time|Tests run)|shortMsg' round.txt || true
  grep -A12 'INSTRUMENTATION_STATUS: stack=' round.txt | grep -vE 'at (org.junit|androidx|java\.|android\.app|jdk)' | cut -c1-300 || true
  adb logcat -d -s SalepTest:I | grep -o 'SalepTest.*' || true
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
