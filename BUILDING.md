# FAST Video Downloader 2.0.4

A shared interface with native Windows and Android hosts. Both hosts run yt-dlp
and FFmpeg locally. The Browse tab starts at Google and can send the current
page address to Download by link.

## Windows x64

Install Node.js 22 or newer and NSIS 3. From this directory in PowerShell, run:

```powershell
.\build_windows.ps1
```

The script fetches yt-dlp, FFmpeg/FFprobe, and Deno from their release sources
when missing. It installs the pinned JavaScript dependencies, packages Electron,
and writes the unsigned installer to `dist\FAST Video Downloader 2.0.4.exe`.
The installer requests administrator access and installs for all users under
`C:\Program Files\FAST Technologies\FAST Video Downloader` by default.
It creates a shortcut under **Start → FAST Technologies**, an Installed Apps
entry with its estimated size, and an optional desktop shortcut. The installer refreshes
the Start menu icon when updating. The app also
shows its installation size in Settings.
Launching FAST again brings the existing app window forward.

For development, run `npm ci` and then `npm start`. Set the default folder
through Settings. The engine tools can reside in `windows/tools`, or yt-dlp and
FFmpeg can be available on PATH when developing.

## Android

Install JDK 17 or 21, Android SDK Platform 35, Android Build Tools 35, and
Gradle 8.10.2. Set `ANDROID_HOME` to the SDK directory, then run:

```sh
cd android
./gradlew :app:assembleDebug
```

On Windows use `gradlew.bat :app:assembleDebug`. The APK is at
`android/app/build/outputs/apk/debug/app-debug.apk`. It is signed with a debug
key for sideloading. Configure a release key and use `assembleRelease` for
distribution. Preserve that key for later updates. Android 10 or newer and
ARM64, 32-bit ARM, or x86-64 are supported by this build configuration.

The default destination is **Downloads / FAST Video Downloader**. Android's
folder picker limits the locations an app can write to. On Android 11+ the
Downloads root itself cannot be granted through that picker. Choose a writable
subfolder or use the default. Turn on **Run downloads in background** in Settings
and allow notifications to keep a transfer running when you switch apps.
The notification shows download progress and speed and opens FAST when tapped.
Android first stages media in app storage, then copies completed files to the
selected folder. This requires temporary free space in app storage.

The Android build includes the official yt-dlp 2026.11.23 zipapp in
`android/app/src/main/res/raw/ytdlp`, including its YouTube JavaScript components.
The app verifies the bundle by SHA-256, replaces older installed copies at
startup, and retains newer copies. When updating the bundled zipapp, verify
the upstream release checksum and update both the release and checksum in
`BundledYtDlp.java`.

## Releases and app updates

Version 2 checks the latest stable release in `fasttech-source/FASTVD` at
startup. Attach the Windows x64 installer and Android APK to a stable GitHub
Release with a tag such as `v2.0.4`. The updater checks the GitHub asset size
and SHA-256 digest. Name the assets `FAST-Video-Downloader-2.0.4.exe` and
`FAST-Video-Downloader-2.0.4.apk`, with the release version in both names.

Build the Android APK with `:app:assembleRelease` and sign the unsigned
output with `apksigner`. Keep the private version 2 signing key outside the
repository and reuse it for later Android releases. Increase both
`versionCode` and the app version for each published Android update.
On Android, verified update APKs stay in **Downloads / FAST Video Downloader**.
FAST closes its task after handing the APK to the Android installer. Confirm
the installation, then tap **Open** to relaunch the app.

Write brief release notes in the GitHub release body. The optional
`fastvd-notes` HTML comment can hold a JSON object with notes keyed by
language, such as `en` and `fa-AF`. The app uses the English notes when a
translation is unavailable.

## Downloader and filter behavior

- Choose MP4 video, Video (original format), or MP3 audio. For video, choose Auto or a
  maximum height. Direct media streams can be selected when the site omits the
  resolution. Quality checks use the first item from a playlist. Format,
  video quality, and **Start download** are disabled during the check, which
  times out after 45 seconds.
  A single-video download can reuse the link information from a recent check.
  Progress includes separate video and audio streams and reaches 100%
  once the output is saved. **Open file** opens the most recently saved media
  with the system's associated app. Cancel and in-app exit require confirmation
  during an active download.
- Switching from Browse to Download by link pauses browser media and keeps the
  page available at its current location.
- A paused job can resume in the same app session with the original URL, format,
  quality, and destination. If a connection drops, FAST keeps the job, shows
  **Resume**, and retries automatically while the app can run. Transfers
  continue from saved bytes when supported by the source. FAST can reuse the
  resolved media links for a single-video download and refresh them when needed.
  If access to the media is refused, an interrupted job can keep its partial file
  available to resume in the current app session.
- Up to three downloads run at once. Additional downloads wait for a slot.
  Each row has its own progress, current format and quality, pause or resume,
  and cancel controls. Progress shows the bytes transferred, the total when
  available, and displays the estimated time, transferred size, and speed under the bar. Playlist items start as the site
  returns them and show the progress of the current file. Completed rows show
  the saved size and are kept between sessions. **Clear
  history** clears completed rows and leaves saved media in the download folder.
- The adult-content setting defaults to blocked. It covers the domains in
  `ui/domains.txt`, applies Google SafeSearch to supported Google search URLs,
  and asks yt-dlp to skip items marked 18+. Unclassified sites, untagged items,
  and pages with mixed content can still appear. The switch can be changed from
  Settings and affects subsequent download jobs.
- FAST checks for upstream yt-dlp updates at startup and shows available updates
  below the version footer. App and engine updates show a progress bar, the
  transferred size, and download speed. Success messages clear after five seconds. Started updates resume from saved
  bytes on reopening when the server supports ranges. Android uses a foreground
  service for update downloads while the screen is locked.
  Source site changes can still affect quality detection or media availability.
- The bundled Aparat extractor reads title and format data from Aparat's
  public video metadata and honors the site's download setting.
- **Enable logs** in Settings starts recording quality checks, download steps,
  warnings, and errors for the current session. It defaults to off.
  **Clear log** empties the entries and **Copy log** copies them. The log shows
  only the origin of a URL and masks home-folder account names.

## Upstream components

Electron and its Chromium notices ship in the Windows install. The FFmpeg
binary license ships beside the Windows command-line tools. Upstream source
projects are [Electron](https://github.com/electron/electron),
[yt-dlp](https://github.com/yt-dlp/yt-dlp),
[Deno](https://github.com/denoland/deno),
[FFmpeg](https://github.com/FFmpeg/FFmpeg),
[the Windows FFmpeg build](https://www.gyan.dev/ffmpeg/builds/), and
[youtubedl-android](https://github.com/yausername/youtubedl-android).
