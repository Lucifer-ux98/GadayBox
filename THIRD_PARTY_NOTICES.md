# Third-party software

GadayBox is built on the work of others. It does not copy their source into this repository; they are installed or downloaded
when you build the app.

| Software | Used for | License |
|---|---|---|
| [yt-dlp](https://github.com/yt-dlp/yt-dlp) | finding and downloading media | Unlicense |
| [FFmpeg](https://ffmpeg.org) | joining video and audio, converting to MP3 | LGPL / GPL (depends on the build) |
| [aria2](https://aria2.github.io) | magnet links and torrents | GPL-2.0-or-later |
| [Deno](https://deno.com) | the JavaScript engine YouTube needs | MIT |
| [Flask](https://flask.palletsprojects.com) | the local web server | BSD-3-Clause |
| [pywebview](https://pywebview.flowrl.com) | the Windows window | BSD-3-Clause |
| [spotDL](https://github.com/spotDL/spotify-downloader) | reading Spotify links | MIT |
| [youtubedl-android](https://github.com/yausername/youtubedl-android) | yt-dlp, ffmpeg and aria2c inside the Android app | GPL-3.0 |
| [Open-Meteo](https://open-meteo.com) | the weather for the Android "Auto" mood (a web service, not bundled; data CC BY 4.0) | non-commercial use is free |

Because the Android app includes GPL-3.0 components, GadayBox as a whole is released under the GPL-3.0 (see `LICENSE`).
The Windows build scripts download FFmpeg and aria2c at build time; check their licenses before redistributing a build that includes them.
