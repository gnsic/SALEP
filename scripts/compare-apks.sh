#!/usr/bin/env bash
# Checks that two APKs have the same files, except for the native libraries.
# The emulators can't run the arm64 release. This proves that what they test, the smoke build, is the same app.
# Usage: scripts/compare-apks.sh <apk> <apk>
set -euo pipefail

files() { unzip -v "$1" | awk '$7 ~ /^[0-9a-f]{8}$/ && $8 !~ /^lib\// { print $7, $8 }' | LC_ALL=C sort -k 2; }

one="$(files "${1:?Usage: scripts/compare-apks.sh <apk> <apk>}")"
two="$(files "${2:?Usage: scripts/compare-apks.sh <apk> <apk>}")"
grep -q ' classes.dex$' <<< "$one" || { echo "FAIL: no code found in $1" >&2; exit 1; }
diff <(echo "$one") <(echo "$two") || { echo "FAIL: $1 and $2 are not the same app" >&2; exit 1; }
echo "PASS: $(wc -l <<< "$one") files are the same in both APKs"
