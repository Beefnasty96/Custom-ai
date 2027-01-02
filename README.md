# Contained

An Android app that runs an open AI model on the phone, with or without a connection. It searches a library of files, notes, code and web pages when it answers. One library is shared by every project and kept for good, and a project can also have files of its own.

Pick a folder on the phone under **Library** and the shared library is also kept there as plain text files, which stay if the app is removed. Pages from the web are trimmed when they are saved. While the app is open and idle, the model condenses the longer ones into notes, one fact to a line, with a link to the original. Manuals, code, tables and your own files are kept word for word.

When the phone is online, the app can search the whole web through [Tavily](https://tavily.com), look things up on Wikipedia and in the Godot manual, open links, and read up on topics you name. It saves what it finds to its library, so it still has it offline. Search words are sent to those sites. The model, chats and library stay on the phone, and a switch turns the web off.

**Create** makes pictures and short videos from a description, offline. Pictures use Bonsai Image 4B, a one-time 4.3 GB download, and 2.5 GB more for the larger size. Videos use LTX-Video on the phone's AI chip: 1 second is a 5.5 GB download, and 5 seconds is 2.7 GB more. They are 512 × 320. They have no sound, and only work on phones with the Snapdragon 8 Gen 2 (SM8550), such as the Galaxy S23 Ultra. Pictures and videos are machine generated; say so when you share them.

**Library > Learn from a video or recording** has the chat model listen to a video on the phone and look at its frames, then saves notes with times to the library. It reads files on the phone, not links to video sites.

**Maps** works as an offline GPS. Download a state or country once over Wi-Fi, and after that the map, the search and spoken turn-by-turn directions for driving, biking and walking need no connection. The position comes from the phone's GPS and stays on the phone. Maps come from OpenStreetMap. In the US, house numbers come from public address records, and from the Census Bureau's number ranges where no records are open. When the app only knows about where a number is, it says so. Elsewhere the numbers are the ones in OpenStreetMap. There is no live traffic.

**Property lines** cover the Michigan counties that publish their records openly. The phone gets a county straight from that county's own public server, once, over Wi-Fi. After that the lines are on the map when you zoom in, and tapping a lot shows its owner, address, size and parcel number. Some counties publish the lines without owners. The records are only as good and as recent as the county's, and the lines are not a survey. `app/src/main/assets/lots-michigan.json` lists every source.

Roleplay projects, for adults, use a model of their own: [L3-8B-Stheno-v3.2](https://huggingface.co/Sao10K/L3-8B-Stheno-v3.2), a 4.9 GB download. They are text only, stay on the phone, don't use the web or the library, and keep to fictional adult characters.

## Install

1. In the phone's browser, download [Contained.apk](https://github.com/Beefnasty96/Custom-ai/raw/downloads/Contained.apk) and open it.
2. In the app, download a Gemma 4 model through your browser, then choose the downloaded file.
3. Add files in **Library**. [LootShoot-library.zip](https://github.com/Beefnasty96/Custom-ai/raw/downloads/LootShoot-library.zip) holds the Loot Shoot game's scripts.

## Build

JDK 21, Gradle 8.14, Android SDK 36, NDK 29.0.13113456 and CMake 3.31.6. The build fetches llama.cpp, or uses a local copy named by `LLAMA_CPP`. Set `ANDROID_HOME`, then run `gradle :app:assembleRelease`. Without `CONTAINED_SIGNING` pointing at a signing properties file, the build uses the debug key, which can't update an installed release.

Tests: `gradle :core:test :app:testDebugUnitTest`

Borrowed code and models are listed in [THIRD_PARTY.md](THIRD_PARTY.md).
