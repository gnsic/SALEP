# SALEP: working rules

Precise, offline Android video editor. Rust decides, Kotlin draws and decodes. Read `ARCHITECTURE.md` before changing the data model, the bridge or anything to do with time.

**Status:** design only. The commands below start working when milestone M0 adds the scaffold.

## Commands

Run from the repository root.

```sh
# Rust
cargo fmt --check
cargo clippy --all-targets -- -D warnings
cargo test

# Android
./gradlew assembleDebug             # debug APK with the Rust library inside
./gradlew testDebugUnitTest         # JVM tests, including the desktop bridge test
./gradlew connectedDebugAndroidTest # needs a device or emulator
scripts/verify-apk.sh app/build/outputs/apk/debug/app-debug.apk
```

Emulators need KVM. Without it, as in cloud sessions, rely on CI for `connectedDebugAndroidTest`.

## Versions

| Tool | Version |
|---|---|
| Rust | 1.100.1 |
| `jni` crate | 0.22.5 |
| Android Gradle Plugin | 9.5.3 |
| Compose BOM | 2026.12.00 |
| NDK | r30 |
| minSdk | 29 |

M0 confirms these with a real build and pins the rest (Gradle wrapper, Kotlin, compileSdk, targetSdk). Change a version only in its own commit.

## Fixed: never change these

- Application ID and namespace: `io.github.gnsic.salep`
- Native library: `libsalep_jni.so`
- License: GPL-3.0-or-later
- ABIs: release `arm64-v8a`; debug `arm64-v8a` and `x86_64`
- A project's timebase after creation

## Rust

- No `f32` or `f64` in `salep-core`.
- Store time as whole project frames. Convert from the absolute frame number, never by adding up durations.
- Use only the frame and audio rules in `ARCHITECTURE.md` section 2. The 3/7 sampling point is deliberate; do not "simplify" it to the start or middle of a frame.
- No `unwrap`, `expect` or `panic!` outside tests. Return typed errors.
- `unsafe` only in `salep-jni`.
- Editing logic goes in `salep-core`, never in `salep-jni`.
- Write the failing test first. Use property tests for time and timeline rules.

## Kotlin

- No timeline maths. Turn a touch position into a frame number once, then ask Rust.
- Only `NativeCore` declares `external` functions. When one changes, update its Rust function and the round-trip test in the same commit.
- Decoding, encoding and file access never run on the main thread.
- No allocation per frame during playback.
- Preview and export use the same renderer.

## Zero bloat

- No FFmpeg, Media3, dependency-injection, navigation, image-loading or JSON libraries.
- No network code, analytics or crash reporting.
- **No permissions, not even INTERNET.**
- A new dependency needs a written reason in the pull request and the owner's approval. This includes test and build dependencies.
- No placeholder screens, mocked features or unused options.

## Before saying something works

1. Run the Rust checks and tests.
2. Build a real APK, here or in CI.
3. Run `scripts/verify-apk.sh` on that APK.
4. Confirm the bridge round-trip tests passed.

Report what ran and what did not. Never skip or weaken a test to get a pass.

## CI and releases

- `ci.yml` runs on every push and pull request. `release.yml` runs on `v*` tags.
- Use only official `actions/*`, pinned to a full commit hash.
- Work on a branch and open a draft pull request. Do not push to `main`.
- **Never push a version tag or publish a release without the owner's explicit approval for that version.** CI must be green first.
- Never print, commit or ask for signing keys or passwords. The owner adds them as GitHub Secrets.
