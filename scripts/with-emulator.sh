#!/usr/bin/env bash
# Starts a headless Android emulator, runs a command, then stops the emulator.
# Needs KVM. Usage: scripts/with-emulator.sh <system image> <command> [arguments]
set -euo pipefail

image="${1:?Usage: scripts/with-emulator.sh <system image> <command> [arguments]}"
shift
: "${ANDROID_HOME:?ANDROID_HOME is not set}"
[ -w /dev/kvm ] || { echo "The emulator needs write access to /dev/kvm" >&2; exit 1; }

tools="$ANDROID_HOME/cmdline-tools/latest/bin"
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
export ANDROID_AVD_HOME="${ANDROID_AVD_HOME:-$HOME/.android/avd}"
export ANDROID_SERIAL=emulator-5554
mkdir -p "$ANDROID_AVD_HOME"

(yes || true) | "$tools/sdkmanager" --licenses > /dev/null
"$tools/sdkmanager" --install emulator platform-tools "$image" > /dev/null
echo no | "$tools/avdmanager" create avd --force --name salep-test --package "$image" --device pixel_5

log="$(mktemp)"
emulator -avd salep-test -port 5554 -no-window -no-audio -no-boot-anim -no-snapshot \
  -gpu swiftshader_indirect -memory 3072 > "$log" 2>&1 &
pid=$!
trap 'kill "$pid" 2> /dev/null || true; wait "$pid" 2> /dev/null || true' EXIT

booted() { [ "$(adb shell getprop sys.boot_completed 2> /dev/null | tr -d '\r')" = 1 ]; }
for _ in $(seq 150); do
  booted && break
  kill -0 "$pid" 2> /dev/null || { cat "$log" >&2; echo "The emulator stopped early" >&2; exit 1; }
  sleep 2
done
booted || { cat "$log" >&2; echo "The emulator did not start within 5 minutes" >&2; exit 1; }

for setting in window_animation_scale transition_animation_scale animator_duration_scale; do
  adb shell settings put global "$setting" 0
done
adb shell input keyevent 82
echo "Page size: $(adb shell getconf PAGE_SIZE | tr -d '\r')"

"$@"
