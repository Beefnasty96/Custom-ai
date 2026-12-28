# Contained

An Android app that runs an open AI model on the phone, with or without a connection. Each project has its own chats and its own library of files, notes and code that the model searches when it answers.

When the phone is online, the app can search the whole web through [Tavily](https://tavily.com), look things up on Wikipedia and in the Godot manual, open links, and read up on topics you name. It saves what it finds to the project's library, so it still has it offline. Search words are sent to those sites. The model, chats and library stay on the phone, and a switch turns the web off.

**Pictures** makes pictures from a description, offline, with Bonsai Image 4B. It needs a one-time 4.3 GB download, and 2.5 GB more for the larger size. **Library > Learn from a video or recording** has the chat model listen to a video on the phone and look at its frames, then saves notes with times to the library. It reads files on the phone, not links to video sites.

## Install

1. In the phone's browser, download [Contained.apk](https://github.com/Beefnasty96/Custom-ai/raw/downloads/Contained.apk) and open it.
2. In the app, download a Gemma 4 model through your browser, then choose the downloaded file.
3. Add files in **Library**. [LootShoot-library.zip](https://github.com/Beefnasty96/Custom-ai/raw/downloads/LootShoot-library.zip) holds the Loot Shoot game's scripts.

## Build

JDK 21, Gradle 8.14 and Android SDK 36. Set `ANDROID_HOME`, then run `gradle :app:assembleRelease`. Without `CONTAINED_SIGNING` pointing at a signing properties file, the build uses the debug key, which can't update an installed release.

Tests: `gradle :core:test :app:testDebugUnitTest`

Borrowed code and models are listed in [THIRD_PARTY.md](THIRD_PARTY.md).
