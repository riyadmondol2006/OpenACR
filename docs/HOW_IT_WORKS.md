# How it works

## The problem

Since Android 9, apps cannot listen to a phone line, and since Android 10 the microphone is muted for most apps during a call. An accessibility
service may still listen, but only through the microphone, so the other person is faint or missing. In calls over WhatsApp or Telegram the other
voice is ordinary app playback, which Android also keeps from other apps.

## The engine

Android's own shell, the one developers reach over USB, may capture both. The engine is a small part of OpenACR
([priv](../app/src/main/java/com/riyadm/openacr/priv)) that runs with these rights. It is started in one of three ways:

- **Pairing**: OpenACR connects to the phone's own wireless debugging, on the phone itself. Android 11 and later, no root, no computer.
- **Shizuku**, if it is installed.
- **Root**.

Once started it runs until the phone restarts, also with wireless debugging off. After a restart OpenACR starts it again by itself as soon as there is
Wi-Fi, because the engine gave it the right to switch wireless debugging on for a moment.

After pairing, *USB debugging* has to stay on, and the phone should ask nothing more of the USB port than charging (*Default USB configuration: No data
transfer*). Android ends everything started through debugging when the last kind of debugging is switched off, and when the USB mode changes. OpenACR
notices and starts the engine again. With root or Shizuku started by root none of this matters.

The engine only answers the app it was started for. Its connection is delivered to a receiver that only the shell can reach, and every request is
checked against the app's user id.

## One recording, step by step

1. **Noticing the call.** Phone state broadcasts, the audio mode, call notifications and the engine all report to
   [CallBrain](../app/src/main/java/com/riyadm/openacr/detect/CallBrain.kt). One of them is enough. None of them polls, so nothing runs between calls.
2. **Deciding.** [Policy](../app/src/main/java/com/riyadm/openacr/detect/Policy.kt) applies the rules. When in doubt it records.
3. **Capturing.** [Ladder](../app/src/main/java/com/riyadm/openacr/record/Ladder.kt) starts with the method that worked best on this phone. Exact zeros mean that
   nothing is connected, so it moves on to the next one, while the recording goes on. A call that is still ringing or on hold looks the same, so no
   verdict is final: it rests on the method with the microphone and looks at the others again, also at other sample rates.
4. **Aligning.** [TimelineMixer](../app/src/main/java/com/riyadm/openacr/dsp/TimelineMixer.kt) puts both sides on one clock. Some phones return the same sound for both
   sides; that is noticed and stored as one channel.
5. **Writing.** Encoded packets go to a [journal](../app/src/main/java/com/riyadm/openacr/record/Journal.kt), flushed every half second. If the app dies, the
   engine continues into a file of its own, and both parts are joined later.
6. **Finishing.** The journal becomes an M4A, Ogg, FLAC, AMR or WAV file without encoding again. It is deleted only after the finished file was checked.
7. **Checking.** Speech on each side is measured. A silent or one-sided recording is reported at once, and the method is ranked lower next time.

## Capture methods

| Method | Phone calls | Calls in apps | Needs |
|---|---|---|---|
| Uplink and downlink apart | both sides, stereo | | engine |
| Downlink and microphone | both sides, stereo | | engine |
| Call line in stereo | both sides, stereo | | engine |
| Mixed call line | both sides, mono | | engine |
| App playback and microphone | | both sides, stereo | engine, Android 11+ (14+ without root) |
| Microphone through the engine | your side | your side | engine |
| Voice recognition source | your side, theirs faint | your side, theirs faint | accessibility service |

Phone makers change audio drivers, so no app can promise every method on every model. That is why OpenACR tries, checks and tells.

## Without the engine

OpenACR also works with nothing but its accessibility service, the way Cube ACR does without its helper. It then hears calls through the microphone: your
own voice well, the other person only as far as the microphone picks them up. A loudspeaker helps (*Settings › Sound*). On Android 8 and 9 the phone
line itself is tried first, because some phones still allow it.

If the engine cannot be started one way, OpenACR tries the other ways that were set up before. If none works at the start of a call, it records through the
microphone at once and changes over as soon as the engine is there, in the same recording.

## Nothing phones

We found no single published cause for call recorders failing on Nothing and CMF phones, and had none to test on. What reports of phones with the same
chips describe is a phone line that delivers pure silence in mono, or only at one sample rate, and downlink sound that is missing on some MediaTek
models. OpenACR therefore also opens the line in stereo and at other rates, treats a nearly silent line as dead, and falls back to downlink plus
microphone while the call is running. On these phones, set the battery use of OpenACR to *Unrestricted*, and do not run the phone's own call recorder at
the same time. Reports from owners are welcome.

## Known limits

- After a restart, nothing is recorded until the phone was unlocked once. Android keeps app storage encrypted until then.
- On Android 11 and later the paired engine needs Wi-Fi once after each restart. Any network will do, also one without internet. Until then the
  accessibility service records.
- Android 8 to 10 has no wireless debugging on the phone itself. There the engine needs root, or Shizuku started from a computer.
- Two calls in apps that follow each other within a second and a half become one recording.
- Banking or "advanced protection" modes that forbid accessibility services or debugging also forbid recording.
