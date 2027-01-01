#!/usr/bin/env bash
# Checks that an APK really contains a working Rust library, has the version from Cargo.toml and
# asks for no permissions.
# Usage: scripts/verify-apk.sh <apk> [expected ABIs, separated by spaces]
# Without a list, a debuggable APK must have arm64-v8a and x86_64, and a release arm64-v8a only.
set -euo pipefail

apk="${1:?Usage: scripts/verify-apk.sh <apk> [\"abi abi\"]}"
root="$(cd "$(dirname "$0")/.." && pwd)"
: "${ANDROID_HOME:?ANDROID_HOME is not set}"
version() { sed -nE "s/^$1 = \"([^\"]+)\"$/\1/p" "$root/gradle/libs.versions.toml"; }
tools="$ANDROID_HOME/build-tools/$(version buildTools)"

app_id=io.github.gnsic.salep
lib=libsalep_jni.so
# AndroidX adds this private permission for its own use. Nothing else is allowed.
allowed_permission="$app_id.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"

fail() { echo "FAIL: $*" >&2; exit 1; }
same() { [ "$2" = "$3" ] || fail "$1: expected [$2], found [$3]"; echo "ok: $1: $3"; }
sorted() { tr ' ' '\n' | sed '/^$/d' | LC_ALL=C sort -u | paste -sd' ' -; }

[ -f "$apk" ] || fail "no such file: $apk"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

badging="$("$tools/aapt2" dump badging "$apk")"
same "application ID" "$app_id" "$(sed -nE "s/^package: name='([^']+)'.*/\1/p" <<< "$badging")"
core="$(sed -nE 's/^version = "([^"]+)"$/\1/p' "$root/Cargo.toml")"
IFS=. read -r major minor patch <<< "$core"
same "version name" "$core" "$(sed -nE "s/^package: .* versionName='([^']+)'.*/\1/p" <<< "$badging")"
same "version code" "$((major * 10000 + minor * 100 + patch))" "$(sed -nE "s/^package: .* versionCode='([^']+)'.*/\1/p" <<< "$badging")"
same "minimum API" "$(version minSdk)" "$(sed -nE "s/^minSdkVersion:'([^']+)'.*/\1/p" <<< "$badging")"

if [ $# -ge 2 ]; then
  expected="$2"
elif grep -q '^application-debuggable' <<< "$badging"; then
  expected="arm64-v8a x86_64"
else
  expected="arm64-v8a"
fi

unzip -q "$apk" 'lib/*' -d "$work" || fail "the APK has no native libraries"
same "ABIs" "$(sorted <<< "$expected")" "$(find "$work/lib" -mindepth 1 -maxdepth 1 -printf '%f ' | sorted)"

kotlin="$root/app/src/main/kotlin/io/github/gnsic/salep/core/NativeCore.kt"
prefix=Java_io_github_gnsic_salep_core_NativeCore_
declared="$(sed -nE 's/.*external fun ([A-Za-z0-9]+).*/\1/p' "$kotlin" | sorted)"
[ -n "$declared" ] || fail "no external functions found in NativeCore.kt"

for abi in $expected; do
  so="$work/lib/$abi/$lib"
  [ -f "$so" ] || fail "$abi: $lib is missing"

  case "$abi" in
    arm64-v8a) machine=AArch64 ;;
    x86_64) machine="Advanced Micro Devices X86-64" ;;
    *) fail "unknown ABI: $abi" ;;
  esac
  same "$abi CPU type" "$machine" "$(readelf -hW "$so" | sed -nE 's/^ *Machine: *//p')"

  exported="$(readelf --dyn-syms -W "$so" | awk -v p="$prefix" \
    '$4 == "FUNC" && $7 != "UND" && index($8, p) == 1 { print substr($8, length(p) + 1) }' | sorted)"
  same "$abi bridge functions" "$declared" "$exported"
done

while IFS= read -r so; do
  while read -r align; do
    (( align >= 0x4000 )) || fail "${so#"$work"/}: segment aligned to $align, needs 0x4000"
  done < <(readelf -lW "$so" | awk '$1 == "LOAD" { print $NF }')
  echo "ok: 16 KB segments: ${so#"$work"/}"
done < <(find "$work/lib" -name '*.so' | sort)
"$tools/zipalign" -c -P 16 4 "$apk" || fail "libraries are not aligned to 16 KB inside the APK"
echo "ok: 16 KB alignment inside the APK"

for text in LICENSE THIRD_PARTY_LICENSES.txt; do
  unzip -p "$apk" "assets/$text" | cmp -s - "$root/$text" || fail "$text in the APK is missing or not the one in the repository"
done
echo "ok: license texts"

requested="$("$tools/aapt2" dump permissions "$apk" | sed -nE "s/^uses-permission[^:]*: name='([^']+)'.*/\1/p" \
  | { grep -vxF "$allowed_permission" || true; } | sorted)"
same "permissions" "" "$requested"

echo "PASS: $apk"
