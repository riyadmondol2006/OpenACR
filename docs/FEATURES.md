# Features, compared with Cube ACR

What Cube ACR (versions 2.4.281 and 2.4.299) and its Helper 1.0.32 offer, and where the same thing is in OpenACR. OpenACR was written from scratch: it contains no
code, text or artwork of the original.

## Everything the original does

| Cube ACR | OpenACR |
|---|---|
| Records phone calls | Yes, both sides when the engine is on |
| Records WhatsApp, Telegram, Signal, Viber, Messenger, LINE, WeChat, Zoom, Meet, Slack and others | All 32 of its apps plus more than 50 others, and any app that shows a call notification |
| Separate Helper app | Not needed, everything is in one app |
| ADB call-line recording (Helper) | Built in, also for calls in apps |
| Dictaphone | Voice notes: button, home screen widget, app shortcut |
| Automatic recording, callers to record, callers to leave out, unknown numbers | *What to record* and *Rules for callers* |
| Skip headset calls | Yes |
| Audio source, clarity level, delay, force modes, loudspeaker, call volume | *Sound*; on automatic the app finds the best source itself |
| Normalize speed (Galaxy S20) | Automatic: wrong recording speed is measured and corrected |
| AMR and three MP4 quality levels | M4A in three levels, Opus, AMR, FLAC, WAV |
| Services to record | *Calling apps* |
| Split by incoming calls | Yes |
| Recording widget, left or right side, hide controls, notification controls | Floating button, notification, quick settings tile |
| Volume button control | Yes |
| Post-call actions | Notification or card with listen, star, delete, never record |
| Shake to mark, strength, vibration | Yes, with a live test; marks can also be named and added while listening |
| Geotagging, passive mode, refresh addresses, map | Yes, with OpenStreetMap and without Google services |
| Caller announcement | Yes, for phone and app calls |
| Stars, auto star, comments, search, sort by date, name, size, type and direction | Yes; search also covers notes, places and transcripts |
| Swipe actions, multiple selection, share, delete | Yes, with undo and a trash |
| Player with ±10 s, marks, speed, output device, proximity switch, background playback | Yes, plus loudness per side, skipping of silence and a two-sided waveform |
| Change caller with contact or number, copy number, create or open contact, call again, "Who called me?" | Yes |
| Google Drive, Dropbox, OneDrive, FTP, email backup; Wi-Fi only; starred only; by date; delete after backup; restore | Yes, plus WebDAV/Nextcloud, SFTP, any folder, and encryption |
| SD card and folder choice, moving recordings | Yes |
| Automatic cleanup, short calls, total size | Yes, plus a size limit |
| PIN lock | PIN with fingerprint or face, and growing pauses after wrong tries |
| Dark theme | Light, dark, black, wallpaper colours |
| Help for power management on Xiaomi, Huawei, Meizu | *Health*, for a dozen makers |
| Transcribing (sends you to another paid app) | On the phone, offline, with speaker names |
| Premium, ads, trackers | None. Everything is free |

Left out on purpose: the advertising, the rating prompts and promotions, and "Hide app", which the original removed itself. OpenACR always shows
when it records.

## What Cube ACR cannot do

| Problem | What OpenACR does about it |
|---|---|
| Only one side in WhatsApp and similar apps ("VoIP apps are unaffected" by its ADB mode) | The engine takes the other person's voice from the app's own playback and yours from the microphone |
| Phone calls over Wi-Fi come out silent, because they never touch the phone line | Listens to the line, app sound and the microphone at the same time and takes whatever carries a voice |
| Both sides mixed into one channel | You and them on separate channels, so each can be made louder later |
| Recordings that turn out empty weeks later | Every recording is checked. Silence or a missing side is reported right after the call |
| Stops at the first method that fails | Notices silence *during* the call, changes the method within seconds while the microphone and app sound keep running, and remembers per phone, app and headset what worked |
| A crash or an empty battery loses the recording | Sound is written to a crash-safe journal and turned into a normal file later, also after a restart |
| The phone closes the app during a call | The engine keeps recording on its own and wakes the app again |
| A silent recording is found when it is too late | A warning during the call when not a single sound arrives, and before the next call when something needs fixing |
| Missed calls go unnoticed | The call log is compared with the library twice a day |
| Services that switch themselves off | Switched on again automatically |
| Wireless debugging has to stay on | Only needed for a moment. App updates do not need it at all |
| Slow or crashing with many recordings | Indexed database that loads 60 rows at a time |
| Moving to another phone loses details | Export and import of settings, rules, notes, marks and transcripts, and import of whole Cube ACR folders |
