#!/usr/bin/env bash
# Installs an APK on the connected device or emulator, opens it, and checks that the
# screen shows the version returned by Rust.
# Usage: scripts/smoke-test.sh <apk>
set -euo pipefail

apk="${1:?Usage: scripts/smoke-test.sh <apk>}"
root="$(cd "$(dirname "$0")/.." && pwd)"
app_id=io.github.gnsic.salep
expected="Core $(sed -nE 's/^version = "([^"]+)"$/\1/p' "$root/Cargo.toml")"

# Another build type may be installed with a different signature.
adb uninstall "$app_id" > /dev/null 2>&1 || true
adb install "$apk"
adb logcat -c
adb shell am start -W -n "$app_id/.MainActivity"

for _ in $(seq 20); do
  # uiautomator fails while the screen is still changing, so try again.
  screen="$(adb exec-out uiautomator dump /dev/tty 2> /dev/null || true)"
  if grep -qF "text=\"$expected\"" <<< "$screen"; then
    echo "PASS: the app shows \"$expected\""
    exit 0
  fi
  sleep 1
done

echo "FAIL: \"$expected\" never appeared on screen" >&2
adb logcat -d -t 300 '*:E' >&2
exit 1
