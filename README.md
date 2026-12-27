# VIBE — offline music player for Android

A local-first music player built around lyrics. It plays the audio already on the phone, keeps its
own library and playlists, and puts the words in front of you: synced lyric files, coloured word
effects, live visualizers and a yearly listening recap.

Version 3.10.0 (versionCode 54). Package `com.vibe.music`. Android 10 (API 29) and up, built against
API 35. The signed APK is attached to the [latest release](../../releases/latest).

## What it does

- **Plays what is on the phone.** Every audio file MediaStore knows about — music, recordings,
  voice notes, podcasts, ringtones — with category filters, automatic refresh when something new
  appears, and Open-with support from file managers and chat apps.
- **Lyrics first.** Synced `.lrc` lyrics highlight and scroll with the song, and tapping a line
  seeks to it. Plain text lyrics read as a page. The player also understands per-word timing with
  a colour prefix and named effects (hearts, blood, gold, silver). Lyrics are stored in the app,
  and an attached `.lrc` can be kept beside the song file so it survives a reinstall.
- **Background playback** through a Media3 foreground service, with notification, lock-screen and
  headset controls, and a home-screen widget (cover, song, artist, lyrics above the progress bar).
- **Queue and library** with play-next, reorder, shuffle, repeat, speed, sleep timer, albums,
  artists, folders, favourites, playlists, recents and most played.
- **Mixes and AutoMix.** Home builds mixes from the library and listening history; AutoMix reads
  BPM and key tags and snaps the overlap to bars.
- **Crossfade** from 0 to 12 seconds, timed so the fade-out and fade-in start together.
- **Ringtone, notification and alarm maker** with trimming that never modifies the audio file.
- **Share card and video** for a chosen segment with its lyrics, exported to post as a story.
- **Visualizers** that react to the real audio samples, in twelve styles, plus six cover styles for
  the Now Playing card.
- **Five interface styles and 23 themes**, nine icon sets, ten languages including Arabic (RTL),
  and a launcher icon that follows the chosen style and theme.
- **Info guard**: blur titles, artists, albums and covers, and mask lyrics, so a screenshot or a
  screen share does not reveal what is playing.
- **VIBE Wrapped**, a yearly listening recap.
- **App lock** behind the device's fingerprint, face or PIN.

The interface is a WebView over a native playback service: `assets/index.html` is the UI,
`PlaybackService.kt` is the player, and `MainActivity.kt` is the bridge between them.

## Building it

```
./gradlew assembleRelease
```

Needs JDK 17 and the Android SDK; Gradle fetches Media3, WebKit and the rest on first sync. Open
the project folder (the one with `settings.gradle.kts`) in Android Studio, or build from the
command line with `ANDROID_HOME` set.

The project has no signing config: `assembleRelease` produces an unsigned APK. Add your own
`signingConfigs` block (or use `apksigner`) to sign it. The APK in the release was signed with the
author's private key, which is not in this repository.

`tools/gen_icons.py` regenerates the launcher-icon drawables and the manifest `activity-alias`
entries after a theme or style is added; the theme list is read from `assets/index.html`.

## Where the code is

```
app/src/main/java/com/vibe/music/
  MainActivity.kt        the WebView host and the JS bridge
  PlaybackService.kt     Media3 player, notification, audio tap for the visualizers
  Library.kt             MediaStore scan, library, playlists
  LyricsNet.kt, Sync.kt  lyrics storage and synced-line timing
  Visualizer.kt          FFT over the played samples
  AutoMix.kt, MultiOut.kt, ClipMaker.kt, ShareCard.kt, ShareServer.kt
  Stats.kt               listening history and the yearly recap
  VibeWidget.kt, Art.kt
app/src/main/assets/index.html   the whole interface
```

`CHANGELOG.md` keeps the version-by-version notes from the build history.

## Licence

No licence file is included: the code is published for reading and for building, and all rights
stay with the author. If you want to reuse it, ask.

---

Built by [Youssef Sameh Salah](https://youssefsalah.pythonanywhere.com/) in Cairo.
