#!/usr/bin/env bash
# Checks the signed APK and AAB, and puts everything that a release needs in one folder.
# Usage: scripts/collect-release.sh <tag> <folder>, after ./gradlew assembleRelease bundleRelease with a key.
#   <folder>/files     the APK, the AAB, the license texts and SHA256SUMS
#   <folder>/notes.md  the text of the release
set -euo pipefail

tag="${1:?Usage: scripts/collect-release.sh <tag> <folder>}"
out="${2:?Usage: scripts/collect-release.sh <tag> <folder>}"
cd "$(dirname "$0")/.."
: "${ANDROID_HOME:?ANDROID_HOME is not set}"
build_tools="$(sed -nE 's/^buildTools = "([^"]+)"$/\1/p' gradle/libs.versions.toml)"
apk=app/build/outputs/apk/release/app-release.apk
aab=app/build/outputs/bundle/release/app-release.aab
notes="release-notes/$tag.md"

fail() { echo "FAIL: $*" >&2; exit 1; }

[ -s "$notes" ] || fail "$notes is missing"
scripts/verify-apk.sh "$apk" arm64-v8a

signature="$("$ANDROID_HOME/build-tools/$build_tools/apksigner" verify --verbose --print-certs "$apk")" \
  || fail "the signature of the APK is wrong"
echo "$signature"
if grep -q "CN=Android Debug" <<< "$signature"; then fail "the APK is signed with a debug key"; fi
apk_key="$(sed -nE 's/.*certificate SHA-256 digest: ([0-9a-f]{64})$/\1/p' <<< "$signature" | sort -u)"
[[ "$apk_key" =~ ^[0-9a-f]{64}$ ]] || fail "the APK must have exactly one signer"

# jarsigner also succeeds for files without a signature, so its words count.
verified="$(jarsigner -verify "$aab")" || fail "the signature of the AAB is wrong"
grep -qx "jar verified." <<< "$verified" || fail "the AAB is not signed"
aab_key="$(keytool -printcert -jarfile "$aab" | sed -nE 's/^.*SHA256: ([0-9A-F:]+)$/\1/p' | tr -d ':' | tr 'A-F' 'a-f')"
[ "$aab_key" = "$apk_key" ] || fail "the APK and the AAB have different signers"
echo "ok: the APK and the AAB have the same signer"

abis="$(unzip -Z1 "$aab" 'base/lib/*' | cut -d / -f 3 | sort -u | paste -sd' ' -)"
[ "$abis" = arm64-v8a ] || fail "ABIs in the AAB: expected [arm64-v8a], found [$abis]"
echo "ok: ABIs in the AAB: $abis"

for text in LICENSE THIRD_PARTY_LICENSES.txt; do
  unzip -p "$aab" "base/assets/$text" | cmp -s - "$text" || fail "$text in the AAB is missing or not the one in the repository"
done
echo "ok: license texts in the AAB"

[ ! -e "$out" ] || fail "$out already exists"
mkdir -p "$out/files"
cp "$apk" "$out/files/salep-$tag-arm64-v8a.apk"
cp "$aab" "$out/files/salep-$tag.aab"
cp LICENSE THIRD_PARTY_LICENSES.txt "$out/files/"
(cd "$out/files" && sha256sum -- * > ../SHA256SUMS && mv ../SHA256SUMS . && cat SHA256SUMS)
{
  cat "$notes"
  printf '\n## Check your download\n\n'
  printf '%s\n' "\`sha256sum --check --ignore-missing SHA256SUMS\` checks the files." "" \
    "The SHA-256 fingerprint of the signing certificate, which every later version must also have:" "" \
    '```' "$apk_key" '```'
} > "$out/notes.md"
echo "PASS: $out is ready"
