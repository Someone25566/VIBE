# VIBE 2.0 — Android offline music player

## Open in Android Studio
1. Extract the zip and choose Open on the VIBE folder.
2. Let Gradle sync (JDK 17, internet needed once for Media3 and WebKit).
3. Run on Android 10+ and accept the audio and notification permissions.

## What is in this build
- Finds every audio file in MediaStore: music, recordings, voice notes, podcasts, ringtones, alarms and others, with category filters. Auto-refreshes when new audio appears.
- Add files from anywhere with the system picker, and open audio from file managers or chat apps through Open with VIBE.
- Background playback through a Media3 foreground service with notification, lock-screen and headset controls.
- Native queue with play next, add, reorder, remove and clear. Shuffle, repeat, speed, and a sleep timer with fade-out or end of track.
- Albums, artists, folders, favorites, playlists, recent and most played lists, sorting and search.
- Real ringtone, notification and alarm maker with trimming, saved to the device and optionally set as default.
- Crossfade (0-12 s): the current song blends into the next before it ends, using a second player for the outgoing tail.
- Delete songs from the device (single or multi-select, long-press a row) through the system confirmation dialog.
- Dynamic motion: shared-element transition from the mini player to the full player, track-change slides, page slides, ripple rings, spring buttons. Respects the system reduce-motion setting.
- Share the audio file itself, details sheet, display-only title and artist edits saved inside VIBE.
- Liquid glass interface with artwork-tinted background and 10 themes: Aurora, Rose, Night dim, Emerald, Sunrise, Ocean, Mocha, Light, Lavender, Peach. The status bar and window background follow the theme.
- 10 languages: Arabic (RTL), English, Spanish, French, German, Russian, Chinese, Persian, Japanese, Korean, with correct plural forms.

## Notes
- Metadata edits are stored in the app only; writing tags into the audio file needs a tagging library.
- Setting a default ringtone asks for the Modify system settings permission once.

## What's new in this build
- Five interface styles (Settings > Style, or the palette button on Home): Liquid Glass (original), Spotify, iOS, Neo Brutal and Editorial. Each style has matching dark/light themes, and you can still pick any theme afterwards.
- Cleaner Now Playing screen: the option grid moved into the three-dots menu (queue, speed, sleep timer, playlists, ringtone, edit, share, details, appearance). The heart sits next to the title.
- Apple Music style transitions: crossfade is now on by default (5 s), the ending song fades out while the next one fades in. Pausing fades the sound out and resuming fades it in, including from the lock-screen/notification and headset buttons (toggle in Settings > Crossfade).
- Performance: much smaller background blobs (about 6x less GPU memory), lighter glass blur, animations pause while scrolling, in the background and under the player, GPU-only equalizer bars, off-screen list rows are skipped, cheaper progress updates.


## What's new in v6
- Long-press any song row (Home lists, library, albums, artists, playlists) to open the options menu: play, play next, queue, favorite, playlist, select, ringtone, edit, share, details and delete. Use "Select" inside that menu for multi-select; while selecting, long-press still toggles rows.
- Crossfade rebuilt: the outgoing tail player is started silently and locked to the main player before the handoff, the outgoing song never drops out, and the fade is timed from the moment the next song really starts (no dip or cut between songs).
- Short "Playing next · song name" message when the next song starts on its own. Turn it off in Settings > Crossfade > "Playing next" message.

## What's new in v7
- Crossfade timing: fade-out and fade-in now start at the same instant, exactly the chosen number of seconds before the song ends. The next song is started silently a few hundred ms early (the delay is measured on your phone and learned) so its first sample lands when the fade begins. The fade is driven by the outgoing song's own position, so it finishes exactly when that song ends.
- Smoother animations: the artwork color tint no longer animates a gradient repaint for 1.4 s on every track change (short compositor fade instead), now-playing artwork/blur are only rebuilt when the player is open, color extraction and storage writes are deferred until the transition animation is done, and the glass highlight no longer repaints blurred panels while dragging.

## What's new in v8
- Lyrics: tap the cover on the Now Playing screen to show the lyrics (white text on dark themes, black on light themes). Synced lyrics (.lrc with [mm:ss.xx] timestamps) highlight and scroll with the song, and tapping a line seeks to it. Plain text lyrics are shown as a scrollable page.
- If a song has no lyrics, two options appear: add a lyrics file (.lrc / .txt, UTF-8, UTF-16 or Windows-1256) or write/paste them manually. Use the pencil icon to edit or remove them later.
- Lyrics are stored inside VIBE only (the app has no internet permission, so nothing is downloaded).

## What's new in v9
- Android style (Settings > Style): Material-inspired dark/light themes with rounded surfaces, pill nav indicator and squircle play button. Other styles and themes are untouched.
- Custom background (Settings > Background): pick any image (downscaled and stored privately), optional blur with adjustable intensity and overlay strength. Saved across restarts.
- Persian (RTL) and Japanese added; all new strings exist in all 9 languages. Switching needs no restart.
- Stability: WebView renderer crashes now reload the page instead of closing the app; controller reconnects if the service restarts; bridge/worker calls after destroy are safe; the crossfade engine can no longer throw out of its timer; the fading tail player stops when audio focus is lost (calls); audio-output and network errors are retried in the service from the same position; ACCESS_NETWORK_STATE (normal permission, no phone permission) added for connectivity callbacks.
- Now Playing: swipe the cover/title right for previous, left for next (axis-locked, threshold + velocity, bounce-back at limits).
- Drag to reorder with a handle: queue, songs inside a playlist, and the playlists list. Order is saved.
- AutoMix (Settings > AutoMix): on/off + 2-12 s transition. Reads BPM/key tags (ID3, Vorbis) when present, snaps the overlap to bars and shortens it for clashing tempo/key; files without tags get a duration-based fade. It does not analyse audio, time-stretch, or detect vocals.
- Song mixes on Home: Your mix, Favorites, Fresh finds, Rediscover, Quick hits and top-artist mixes from library + listening history. Open, play, refresh, save as playlist, hide/restore.

## v9.1
- Settings is now a menu: Theme, Icons, Background, Language, Playback (crossfade + AutoMix), Library. Each opens its own page; the back button returns to the menu.
- New dark theme "Blood" (dripping blood, crimson glass, vignette, heartbeat glow on the play button), under Theme.
- Icons: iPhone-style (SF Symbols-like, default) or Classic, switchable under Settings > Icons.

## v9.2
- Wavy progress bar (Settings > Playback > Now playing): the Now Playing progress line waves while a song plays and straightens when paused. Works in every style/theme.
- Icons: 5 sets now (Classic, iPhone style, Light, Bold, Solid).
- Font size (Settings > Font size): 80-130%, applied to all text, with live preview and reset.

## v10
- Equalizer (Settings > Equalizer, also in the Now Playing menu): on/off switch, 9 presets, one slider per band of the device equalizer (usually 5, ±15 dB), plus bass boost and surround when the device supports them. Applied live to every song, including the crossfade tail. Saved across restarts.
- New styles: Discord (blurple, channel-style headers, round avatars, green speaking bars) and GitHub (Primer colors, bordered boxes, orange underline tabs, green primary buttons), each with dark and light themes.
- Korean added (10 languages, all strings translated).
- Open player when a song starts (Settings > Playback > Now playing, on by default). Also applies to files opened from other apps.
- Lyric line under the cover (same place, on by default): shows the current line of synced (.lrc) lyrics while the song plays; tap it to open full lyrics. Plain-text lyrics have no timing, so no line is shown.
- Added MODIFY_AUDIO_SETTINGS (normal permission, no prompt) for the audio effects.

## v11
- Welcome screen on the first launch with the developer's contact info (email, WhatsApp, Facebook, Instagram; the phone number is not displayed). Shown once.
- Settings > About us shows the same contacts. Taps open the mail, dialer, WhatsApp, Facebook or Instagram app (only https, mailto and tel links are allowed by the native bridge).

## v13
- Four new complete icon libraries (Settings > Icons): Duotone (soft tinted fills), Sharp (square caps, mitered corners), Retro (offset shadow) and Neon (soft glow). Each covers every icon in the app and works with every style and theme. Icons now has 9 sets in total.
- Fixed: the "forward" chevron in the Classic set was missing (settings rows had no arrow).

## v14
- Music visualizers under the cover on the Now Playing screen: Mirror, Bars, Wave, Dots, Area and Aurora. They react to the real audio: the player copies the PCM samples it is playing (a pass-through `TeeAudioProcessor`), an FFT turns them into 44 log-spaced bands plus a waveform, and the page draws them at about 45 fps. No RECORD_AUDIO permission is needed and it works on every audio output.
- Tap the visualizer on the Now Playing screen to switch to the next style (the style name flashes briefly). The choice is saved.
- Settings > Playback > Music visualizer: on/off switch and a grid of live-style previews to pick a style. When it is off, nothing is drawn and the audio tap does no work. Translated in all 10 languages.
- Files: `Visualizer.kt` (analysis), `PlaybackService.kt` (audio tap in the main player), `MainActivity.kt` (`Vibe.viz()` bridge call), `assets/index.html` (drawing, UI, settings).

## Dynamic launcher icon

The launcher icon follows the selected style and theme (8 styles x 23 themes = 184 icons). Each combination is an `activity-alias` named `Icon_<style>_<theme>`; the web UI calls `Vibe.setIcon(style, theme)` and `MainActivity` switches the enabled alias when the app leaves the foreground.

To regenerate the drawables and manifest aliases after adding a theme or style, update `STYLES` in `tools/gen_icons.py` (themes are read from `index.html`) and run:

    python3 tools/gen_icons.py


## v10
- Info guard (Settings > Info guard; "Always" or "On capture" mode, per-item toggles): when on, song titles, artists, albums and cover images are blurred everywhere (lists, mini player, Now Playing, queue, details and edit sheets), and lyrics are shown as ***** (full lyrics page, the lyric line under the cover, and the "Playing next" message). A screenshot or screen share does not reveal which song is playing. The notification and lock-screen controls show only "VIBE" without title, artist or cover (applies from the next track change).
- New dark theme "Venom": the Blood theme in black (black drips, black glass, white glow on the play button, progress and active items), with matching launcher icons for every style.
