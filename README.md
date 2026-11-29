# Now Lyrics

Now Lyrics shows the current track and synced lyrics on Android. It works with music apps that expose track metadata and playback through Android's media session, including Spotify, YouTube Music, Apple Music, Amazon Music, TIDAL, and Deezer. On rooted devices, the optional Vector module shows the current line in the native SystemUI status bar. New lines slide up and fade in. Long lines wait 180 ms, scroll horizontally once, and hold at the end until the lyric changes.

The app reads playback information from Android's media session and looks up synced lyrics from [LRCLIB](https://lrclib.net/), [NetEase Cloud Music](https://music.163.com/), [Kugou](https://www.kugou.com/), or [YouTube Music](https://music.youtube.com/). **Auto** tries each source in turn when one has no match; YouTube Music goes first for tracks playing from YouTube Music, where its official timed lyrics are usually the best fit. YouTube Music only contributes timed lyrics, so tracks with plain lyrics fall through to the other providers. Use the source chip in the header to pin a single provider; the info panel shows the lookup outcome for every source tried.

## Demo

![Synced lyrics scrolling in the Android status bar](docs/status-bar-demo.webp)

## Install

1. Download the signed APK from [Releases](../../releases) and install it.
2. Open Now Lyrics and grant notification access.
3. For status-bar lyrics, enable **Now Lyrics** in Vector, select **System UI** (`com.android.systemui`) as the module scope, and restart SystemUI or reboot. Repeat the restart after installing an app update, because the running SystemUI keeps the previous module code.
4. Play a track in your music app. The status-bar clock returns when playback pauses or no timed line is available.

The app targets Android 8.0 and above. The SystemUI hook was tested on a rooted Pixel 5 running Android 17 with Vector 2.2. Status-bar layouts vary by ROM. The info button in the app shows the active media session, lyrics lookup result, and playback timing.

## Experimental Samsung One UI build

The `experimental/one-ui` branch adds a native status-bar clock hook for Samsung SystemUI builds that expose `PhoneStatusBarView` and `QSClockIndicatorView.notifyTimeChanged(QSClockBellSound)`. This build has no Samsung device validation. Follow the Vector setup above. If lyrics stay in the app, check SystemUI logcat for the `NowLyrics` tag and include your Galaxy model and One UI version when reporting an issue.

The Samsung clock callback is documented in the [OneUIX status-bar implementation](https://github.com/SoClear/OneUIX/blob/main/hook/src/main/java/io/github/soclear/oneuix/hook/systemui/statusbar/StatusBar.kt).

## Build locally

Use JDK 17 and install Android SDK Platform 36 and Build Tools 36. Open the project in Android Studio or run the Gradle wrapper.

```sh
./gradlew :app:assembleDebug :app:assembleRelease
```

On Windows use `gradlew.bat`. APKs are written to `app/build/outputs/apk/`. The release APK from a local Gradle build is unsigned.

## Publish a release

GitHub Actions builds and checks the app on pushes and pull requests targeting `main`. To publish, update `versionCode` and `versionName` in `app/build.gradle`, push the commit, and push a matching tag such as `v1.7`. The tag build signs the APK, verifies its signature, and publishes it to Releases.

The repository Actions secret `ANDROID_KEYSTORE_BASE64` holds the project's signing keystore. Releases use the same project-local signing certificate as the APK already installed on the test device.

## Credits

Now Lyrics is based on [AnjanaMadu/StatusbarLyrics](https://github.com/AnjanaMadu/StatusbarLyrics) by [AnjanaMadu](https://github.com/AnjanaMadu). The original project provides the media-session lyrics foundation and the Samsung One UI status-bar hook. This fork adds selectable lyric providers, the playback clock, and YouTube Music support.
