# Contained

An Android app that runs an open AI model entirely on the phone. It has no internet permission. It answers from a library of files that you keep adding to, including PDFs, Word files, notes and whole code projects.

## Install

1. Open the [latest release](https://github.com/Beefnasty96/Custom-ai/releases/latest) in the phone's browser and download `Contained.apk`.
2. In the app, download a Gemma 4 model through your browser, then choose the downloaded file.
3. Add files in **Library**. `LootShoot-library.zip` in the release holds the Loot Shoot game's scripts.

## Build

JDK 21, Gradle 8.14 and Android SDK 36. Set `ANDROID_HOME`, then run `gradle :app:assembleRelease`. Without `CONTAINED_SIGNING` pointing at a signing properties file, the build uses the debug key, which can't update an installed release.

Tests: `gradle :core:test :app:testDebugUnitTest`
