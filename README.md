# SALEP

A precise, offline video editor for Android, written in Rust and Kotlin. It requests no permissions and contains no telemetry.

**Status:** v0.1.0 was released on 2 January 2027. [`release-notes/v0.1.0.md`](release-notes/v0.1.0.md) says what it can do. Layers for video, images, sound and text come with the next version.

- [`ARCHITECTURE.md`](ARCHITECTURE.md): design and roadmap
- [`CLAUDE.md`](CLAUDE.md): build commands and contribution rules

## Build

You need JDK 21, `rustup`, and an Android SDK folder that contains `cmdline-tools/latest`.

```sh
export ANDROID_HOME=/path/to/android-sdk
scripts/setup-android.sh
./gradlew assembleDebug
scripts/verify-apk.sh app/build/outputs/apk/debug/app-debug.apk
```

## License

[GPL-3.0-or-later](LICENSE). The app contains other libraries: [`THIRD_PARTY_LICENSES.txt`](THIRD_PARTY_LICENSES.txt) has their licenses.
