# SALEP: working rules

Precise, offline Android video editor. Rust decides, Kotlin draws and decodes. Read `ARCHITECTURE.md` before changing the data model, the bridge or anything to do with time.

**Status:** v0.1.0 was released on 2 January 2027. Work on v0.2 has begun, with layers for video, images, sound and text, and keyframes for position, size and rotation.

## Commands

Run from the repository root with JDK 21 and `ANDROID_HOME` set.

```sh
# Once: installs the SDK, NDK, Rust toolchain and cargo-ndk
scripts/setup-android.sh

# Rust
cargo fmt --check
cargo clippy --all-targets -- -D warnings
cargo test

# Android
./gradlew assembleDebug             # debug APK with the Rust library inside
./gradlew lintDebug testDebugUnitTest # lint and JVM tests, including the desktop bridge test
./gradlew connectedDebugAndroidTest # needs a device or emulator
scripts/verify-apk.sh app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleSmoke             # minified release build for x86_64 emulators
scripts/smoke-test.py app/build/outputs/apk/smoke/app-smoke.apk # needs an emulator; kills the app to test autosave

scripts/make-licenses.py            # after a dependency changed; CI fails if the license file is out of date

# Only to change the test clips. Needs FFmpeg, which the app, the build and CI never use
scripts/make-fixtures.sh
```

Emulators need KVM. Without it, as in cloud sessions, rely on CI for `connectedDebugAndroidTest`.

## Versions

| Tool | Version |
|---|---|
| Rust | 1.100.1 |
| `jni` crate | 0.22.5 |
| Gradle | 9.9.4 |
| Android Gradle Plugin | 9.5.3 |
| Kotlin | 2.5.0 |
| Compose BOM | 2026.12.00 |
| NDK | r30 (30.0.16248370) |
| cargo-ndk | 4.1.2 |
| compileSdk, targetSdk, minSdk | 37.2, 37, 29 |

The real values live in `gradle/libs.versions.toml`, `rust-toolchain.toml`, `Cargo.toml` and the Gradle wrapper. Change a version only in its own commit, and update this table.

The app version is written once, in the root `Cargo.toml`. Gradle reads it from there. Every version needs release notes in `release-notes/v<version>.md`.

## Fixed: never change these

- Application ID and namespace: `io.github.gnsic.salep`
- Native library: `libsalep_jni.so`
- License: GPL-3.0-or-later
- ABIs: release `arm64-v8a`; debug `arm64-v8a` and `x86_64`. The `smoke` build is `x86_64` and is never published

## Rust

- No `f32` or `f64` in `salep-core`.
- Store time as whole project frames. Convert from the absolute frame number, never by adding up durations.
- Only `setTimebase` changes a project's timebase. It converts edges and origins, never `length` or `sourceIn` (`ARCHITECTURE.md` section 2.6).
- A layer holds clips of one kind. Only a video that covers the whole canvas hides the layers below it (`lowestVisible`); images and text never do.
- Everything that can change over time uses `Keys<V>` (`ARCHITECTURE.md` section 2.7). A value depends only on the keys and the frame, never on the frame before. Cutting a clip changes no frame that is left.
- Sine and cosine come only from `turn.rs`, also for Kotlin.
- Write a field of `project.json` only if it is used, so that projects without layers, turns and keys stay readable for v0.1.0. `ARCHITECTURE.md` section 4.4 says when `schemaVersion` is 2.
- Use only the frame and audio rules in `ARCHITECTURE.md` section 2. The 3/7 sampling point is deliberate; do not "simplify" it to the start or middle of a frame.
- No `unwrap`, `expect` or `panic!` outside tests. Return typed errors.
- `unsafe` only in `salep-jni`.
- Editing logic goes in `salep-core`, never in `salep-jni`.
- Write the failing test first. Use property tests for time and timeline rules.

## Kotlin

- No timeline maths. `TimelineView` turns a touch position into a frame number once, then ask Rust.
- While dragging, show only what `NativeCore.drag`, `dragKey`, `movePicture` and `adjustPicture` return. Send the command once, when the finger lifts.
- Only `NativeCore` declares `external` functions. When one changes, update its Rust function and `app/src/sharedTest/.../NativeCoreTest.kt` in the same commit. That test runs on the desktop and on Android, so it uses no Android classes.
- Decoding, encoding and file access never run on the main thread.
- Save an edit before showing it. `SavedProject` does this; never edit a project any other way.
- Build screens from `ui/kit`: `Button`, `IconButton`, `Choice`, `Field`, `Stepper`, `Slider`, `Dialog`, `TopBar`, `Label`. No Material. Add to the kit instead of styling a control inside a screen.
- Everything touchable is at least 48 dp wide and high (`TouchTarget`). `smoke-test.py` checks this.
- Keep the greys neutral. Use colour only for meaning, because a tint changes how video looks.
- No allocation per frame during playback. Use index loops and reused arrays there; `PlaybackTest` counts objects.
- During playback, the sound is the clock. Never make it wait for the picture, and never work out the time from anything else.
- Draw every layer right after decoding it, before the next one is decoded. Then one decoder is enough, and the picture never depends on how many a phone has.
- Images and texts are premultiplied: blend with `GL_ONE, GL_ONE_MINUS_SRC_ALPHA`. Video is opaque and never blended, with one exception: the outermost pixel of a picture that is turned or has keys is soft. Turn blending off again right after it.
- Mix sound in whole numbers, and round and limit only the finished sum. One sound at 100% must stay bit-identical.
- Preview and export use the same renderers: `FrameRenderer` with `CanvasRenderer`, and `SoundRenderer`.
- An export is exact or it stops. Never leave out a frame, guess the encoder's delay, or keep an unfinished file.
- Only bits that were decoded in one go can be compared. After a seek, AAC decoders invent other noise.
- Never seek with a time that is not in `FrameIndex.keyTimes`, and never start H.264 at an open keyframe. `ARCHITECTURE.md` section 6 says why.
- Never show a frame whose time differs from the one Rust asked for. Say that it can't be shown.
- Never show a picture before the decoder has put out the next one or has ended. Its time can be right while its pixels are still an older frame's.

## Zero bloat

- No FFmpeg in the app, the build or CI. No Media3, dependency-injection, navigation, image-loading or JSON libraries.
- No network code, analytics or crash reporting.
- **No permissions, not even INTERNET.**
- A new dependency needs a written reason in the pull request and the owner's approval. This includes test and build dependencies. Run `scripts/make-licenses.py` after every change, and read what it changed.
- No placeholder screens, mocked features or unused options.

## Before saying something works

1. Run the Rust checks and tests.
2. Build a real APK, here or in CI.
3. Run `scripts/verify-apk.sh` on that APK.
4. Confirm the bridge round-trip tests passed.

Report what ran and what did not. Never skip or weaken a test to get a pass.

## CI and releases

- `ci.yml` runs on pull requests and pushes to `main`. `release.yml` runs on `v*` tags.
- Use only official `actions/*`, pinned to a full commit hash.
- Work on a branch and open a draft pull request. Do not push to `main`.
- **Never push a version tag or publish a release without the owner's explicit approval for that version.** CI must be green first.
- v0.1.0 is signed with a debug key that exists only during the release run. Without signing secrets, `release.yml` does this again, but only if the release notes say so.
- The signing secrets belong to the `release` environment, never to the repository. Only the `build` job of `release.yml` uses them.
- Never print, commit or ask for signing keys or passwords. The owner adds them as GitHub Secrets.
