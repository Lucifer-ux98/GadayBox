# GadayBox

A clean, dark download manager for **Windows** and **Android**, built on [yt-dlp](https://github.com/yt-dlp/yt-dlp), ffmpeg and aria2.
Search YouTube or paste a link, pick a quality, and keep everything in one library.

<p align="center">
  <img src="docs/phone-home.png" width="230" alt="Home screen with a feed of videos">
  <img src="docs/phone-moods.png" width="230" alt="The mood and weather animation menu">
  <img src="docs/phone-quality-autumn.png" width="230" alt="Quality choices with the autumn animation">
</p>
<p align="center"><img src="docs/desktop-results-night.png" width="720" alt="The Windows app with the night animation"></p>

<sub>Screenshots use sample titles and generated thumbnails.</sub>

## Features

- **Search or paste.** Find a YouTube video by name, or paste a link from YouTube, any site yt-dlp supports, Spotify, a plain
  file, a magnet link or a `.torrent`. Playlists let you pick which videos to keep.
- **MP4 or MP3 in one tap.** The MP4 and MP3 buttons open the available qualities right in the list; tap one and the download
  starts. Playing a video never stops while you choose.
- **Watch first.** Tap a title or picture to play it inside the app, with YouTube's player or the app's own ad-free player. Tap the title again to stop it. An optional setting keeps the sound playing with the screen locked, like a music app; with it off, the video pauses when the screen locks and plays again when you unlock. If a video can't be streamed at all, the app quietly saves a small low-quality copy in its private storage, plays it, and deletes it when you close the player or the app (it never shows up in the gallery or Downloads). On Android the video floats in a small window by itself when you leave the app.
- **Next, previous, autoplay and shuffle.** Previous and next buttons sit on the player. When a video ends, the next one in the list starts (in order, shuffled, or off: Settings, Playback). The floating window and the background-play notification have the same previous and next buttons, and the next sound starts by itself with the screen off.
- **Fast downloads.** A file is split into parts that download at the same time. Pause, resume, retry and a speed limit are built in.
- **Torrents that you can manage.** A magnet link shows its file list first, so you only download the files you tick.
- **Library.** Everything you saved, sorted into Video, Music and Other.
- **Mood animations (optional).** A quiet, transparent layer of autumn leaves, snow, rain, sunbeams, steam, stars, frost, hearts, rose petals and more,
  with a very light colour shift on the buttons. Nothing by default; taps pass straight through it. Settings has sliders for speed,
  amount and strength. On Android, **Auto** picks the mood from the weather where you are and the time of day: it asks for your
  approximate location (optional, coarse only), sends that position rounded to about a kilometre to [Open-Meteo](https://open-meteo.com)
  to read the weather, and uses just the time of day if you say no.
- **Looks right on each device.** Windows 11 glass, themes (Midnight and Emerald), a hideable sidebar. Android has a YouTube-style
  home feed built from your earlier searches.

## Get it

### Windows
1. Install Python 3.11 or newer (tick "Add python.exe to PATH").
2. Double-click `build.bat`. It downloads ffmpeg, Deno and aria2c (from PyPI and gyan.dev, so it works without GitHub),
   packages the app and writes the result to `output\`:
   - `GadayBox-portable.zip`: unzip anywhere and run `GadayBox.exe`.
   - `GadayBox-Setup.exe`: made too if [Inno Setup](https://jrsoftware.org/isdl.php) is installed.

If a download is blocked, put `ffmpeg.exe`, `ffprobe.exe`, `deno.exe` or `aria2c.exe` in `build\bin` and run it again.

### Android (10 or newer)
- **On Windows, no GitHub:** double-click `build-apk.bat`. It fetches Java, the Android SDK and Gradle itself (about 1.5 GB the first time).
  The APKs land in `output\`; if unsure, use the `universal` one.
- **Android Studio:** open the `android` folder and choose Build, Build APK.
- **GitHub Actions:** run the *Build Android APK* workflow and download the artifact.

Builds are signed with the debug key unless you add your own (see [`android/README.md`](android/README.md)).

### From source / in a browser
```
pip install -r requirements-desktop.txt
python desktop.py          # the Windows window
python app.py              # or the same app at http://127.0.0.1:5000 in any browser
```
Needs ffmpeg and Deno (or Node) on your PATH. To run it for other devices on your network, set `GADAY_PASSWORD`, `HOST=0.0.0.0`,
and see the `Dockerfile`.

## How it works

One web page (`static/index.html`) is the whole interface on every platform. Each platform brings its own engine:

| | Window | Engine |
|---|---|---|
| Windows | pywebview | Flask server in `app.py` + `downloads.py`, yt-dlp, ffmpeg, aria2c |
| Android | WebView | Kotlin `Backend.kt` answers the same API, using the youtubedl-android library |
| Browser | any | the same Flask server |

```
app.py            local API: search, info, downloads, library, settings
downloads.py      download manager: queue, parts, resume, torrents, Spotify
desktop.py        Windows window and glass effects
static/           the interface (single page) and icons
android/          Kotlin app
build.ps1         Windows build (PyInstaller + Inno Setup), build-apk.ps1 for Android
```

## Where files are saved

- **Windows:** `Downloads\Gaday downloader\Video`, `Music` and `Other` (changeable in Settings).
- **Android:** `Downloads/Gaday downloader`.

## Notes

- **Spotify links** are read with spotDL (Windows) or a small built-in reader (Android) and matched to the same song on YouTube Music.
  Spotify does not provide its audio for download, so quality is YouTube's. This may conflict with Spotify's terms where you live.
- **Torrents** use aria2c. Only download what you have the right to share.
- **yt-dlp** is updated by the app on Android and by reinstalling or `pip install -U yt-dlp` on Windows; sites change often.

## Legal

GadayBox is a front end for yt-dlp and other open-source tools. It is meant for content you own, that is in the public domain,
or that you have permission to save. Downloading copyrighted material without permission may be illegal where you live and
may break a site's terms of service. You are responsible for how you use it. The authors are not affiliated with YouTube, Spotify or Google.

## License

[GPL-3.0](LICENSE). Third-party software is listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
