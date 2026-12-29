<p align="center"><img src="brand/icon.svg" width="112" alt=""></p>
<h1 align="center">OpenACR</h1>
<p align="center">A call recorder for Android that hears both sides: phone calls, WhatsApp, Telegram, Signal and about 90 other apps.<br>Free, open source, no ads, no account, nothing leaves the phone.</p>
<p align="center"><a href="https://github.com/riyadmondol2006/OpenACR/releases/latest"><img src="https://img.shields.io/github/v/release/riyadmondol2006/OpenACR?label=latest&color=3FD9B8" alt="Latest version"></a> <a href="https://github.com/riyadmondol2006/OpenACR/actions/workflows/release.yml"><img src="https://img.shields.io/github/actions/workflow/status/riyadmondol2006/OpenACR/release.yml?branch=main&label=build" alt="Build status"></a></p>
<p align="center"><a href="https://github.com/riyadmondol2006/OpenACR/releases/latest"><b>Download</b></a> · <a href="docs/FEATURES.md">Features</a> · <a href="docs/HOW_IT_WORKS.md">How it works</a> · <a href="docs/PRIVACY.md">Privacy</a></p>

<p align="center">
  <a href="docs/images/1-recordings.webp"><img src="docs/images/1-recordings.webp" alt="The list of recordings" width="30%"></a>&nbsp;
  <a href="docs/images/2-recording.webp"><img src="docs/images/2-recording.webp" alt="A recording with both voices, a note and marks" width="30%"></a>&nbsp;
  <a href="docs/images/3-transcript.webp"><img src="docs/images/3-transcript.webp" alt="The transcript, with who said what" width="30%"></a>
</p>

## What it does

- **Both sides, each on its own channel.** Phone calls come straight from the phone line. In calling apps the other person's voice comes from the app's own
  sound and yours from the microphone. If one voice is too quiet, you can make only that one louder.
- **Finds the best method by itself.** It listens to the phone line, app sound and the microphone at the same time and takes whatever carries a voice, so
  Wi-Fi Calling works too. What suits your phone best is remembered.
- **Does not lose recordings.** The sound is on disk within half a second. If the app is closed, crashes or the battery runs out, the recording is put together
  again later. A silent or one-sided recording is reported right after the call, and calls that were missed are found in the call log.
- **Stays fast.** Tested with 100,000 recordings: opens in a fifth of a second and scrolls smoothly.
- **Uses no power between calls.** Nothing polls. Android wakes the app when a call begins.
- **Writes calls down.** Transcripts with both speakers, made on the phone without internet, and searchable.
- **Backs up where you want.** Nextcloud and other WebDAV servers, SFTP, FTP, email, any folder, Google Drive, Dropbox and OneDrive, encrypted if you like.
- **Moves over from Cube ACR.** Import its folder with stars, notes and marks.

There is also a caller list with rules, notes, marks by shaking the phone, a floating button, a widget, a quick settings tile, voice notes, a map, a PIN or
fingerprint lock, automatic cleanup, a trash, cutting and converting, and an update check. [All features, compared with Cube ACR](docs/FEATURES.md).

## Setting it up

Install the APK from the [latest release](https://github.com/riyadmondol2006/OpenACR/releases/latest) (`arm64-v8a` for nearly every phone) and follow the
steps in the app. There are four ways to record, and OpenACR falls back from one to the next:

| Way | You need | You get |
|---|---|---|
| **Pairing** | Android 11 or later. Pair the app once with the phone's own wireless debugging, no computer | both sides |
| **Shizuku** | the Shizuku app | both sides |
| **Root** | a rooted phone | both sides |
| **Accessibility service only** | nothing else | your voice, the other side as far as the microphone hears it |

After a restart, pairing needs any Wi-Fi network for a moment; OpenACR does the rest itself.

## Which phones

Android 8 and later. It was tested on a Pixel 6 with Android 17 and on emulators with Android 8 and 15. Phone makers change how calls sound inside the
phone, so nobody can promise both sides on every model. *Health › Test the sound* tells you in a few seconds what your phone allows, and
[a report](https://github.com/riyadmondol2006/OpenACR/issues/new/choose) about a model that does not work helps everyone with the same one.
Known limits are listed [here](docs/HOW_IT_WORKS.md#known-limits).

## The law

In many places everyone on a call must know about the recording or agree to it. Check the rules where you live. OpenACR always shows when it records.

## Building

```sh
./gradlew :app:assembleDebug        # needs JDK 21 and the Android SDK
./gradlew :app:testDebugUnitTest :app:lintDebug
```

Kotlin, Jetpack Compose, Room, Media3. Every push to `main` is tested, built, signed and released: [docs/RELEASING.md](docs/RELEASING.md).

## Licence

[GPL-3.0](LICENSE). OpenACR is not connected with Cube ACR; that name belongs to its owner. The font is Manrope, under the
[Open Font License](docs/Manrope-OFL.txt).
