#!/usr/bin/env bash
# Installs the Android SDK parts, Rust toolchain and cargo-ndk that SALEP needs.
# Versions come from gradle/libs.versions.toml and rust-toolchain.toml.
set -euo pipefail
cd "$(dirname "$0")/.."

: "${ANDROID_HOME:?Set ANDROID_HOME to an SDK folder that contains cmdline-tools/latest}"
CARGO_NDK_VERSION=4.1.2

version() { sed -nE "s/^$1 = \"([^\"]+)\"$/\1/p" gradle/libs.versions.toml; }

sdkmanager="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
# `yes` is stopped by a closed pipe once every licence is accepted, which is expected.
(yes || true) | "$sdkmanager" --licenses > /dev/null
"$sdkmanager" --install \
  "platform-tools" \
  "platforms;android-$(version compileSdk).$(version compileSdkMinor)" \
  "build-tools;$(version buildTools)" \
  "ndk;$(version ndk)" > /dev/null

rustup toolchain install
if [ "$(cargo ndk --version 2> /dev/null)" != "cargo-ndk $CARGO_NDK_VERSION" ]; then
  cargo install cargo-ndk --version "$CARGO_NDK_VERSION" --locked --force
fi
