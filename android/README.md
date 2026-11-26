# GadayBox for Android

Open this folder in Android Studio, or let GitHub build it (see the main README).

- Kotlin app with a WebView. The screen is `../static/index.html`, the same page the Windows app uses.
- `Backend.kt` does the work through the youtubedl-android library, which bundles yt-dlp, Python and ffmpeg.
- Minimum Android 10. Saved files go to `Downloads/Gaday downloader`.
- yt-dlp refreshes itself every time the app opens, because YouTube changes often.

## Signing

Release builds are signed with a private key kept **out of the repository**. To use your own, put `gaday-release.jks` and a
`keystore.properties` file (`storePassword=...`, `keyAlias=...`, `keyPassword=...`) in this folder; both are git-ignored.
Without them the build still works and is signed with the standard debug key. Every build signed with the same key can be
installed over the previous one, so keep that key safe and never commit it.
