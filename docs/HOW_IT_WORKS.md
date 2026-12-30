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
3. **Capturing.** A phone call can run over the phone line, or over Wi-Fi, where it is ordinary app sound, and it can change from one to the other
   while people talk. So the engine opens the phone line, the sound of apps and the microphone **at the same time**, and
   [Chooser](../app/src/main/java/com/riyadm/openacr/dsp/Chooser.kt) picks the voices out of them ten times a second. If your side of the line misses your voice, the
   microphone steps in at once. If the same voice arrives in two places, it is kept once.
   Meanwhile [Ladder](../app/src/main/java/com/riyadm/openacr/record/Ladder.kt) looks for the best way to open the line. That differs per phone: two inputs, one in
   stereo, one mixed, at different sample rates. Trying another way does not touch the microphone or app sound. What worked is remembered and comes first
   in the next call.
4. **Aligning.** [TimelineMixer](../app/src/main/java/com/riyadm/openacr/dsp/TimelineMixer.kt) puts all inputs on one clock. It never drops sound that arrives late
   because the phone was busy. Some phones return the same sound for both sides; that is noticed too.
5. **Writing.** Encoded packets go to a [journal](../app/src/main/java/com/riyadm/openacr/record/Journal.kt), flushed every half second. If the app dies, the
   engine continues into a file of its own, and both parts are joined later.
6. **Finishing.** The journal becomes an M4A, Ogg, FLAC, AMR or WAV file without encoding again. It is deleted only after the finished file was checked.
7. **Checking.** Speech on each side is measured. A silent or one-sided recording is reported at once, and the method is ranked lower next time.

## Capture methods

| Method | Phone calls | Calls in apps | Needs |
|---|---|---|---|
| Uplink and downlink apart, plus app sound and microphone | both sides, stereo | | engine |
| Call line in stereo, plus app sound and microphone | both sides, stereo | | engine |
| Downlink, plus app sound and microphone | both sides, stereo | | engine |
| Mixed call line, plus app sound and microphone | both sides | | engine |
| App sound and microphone | both sides over Wi-Fi, stereo | both sides, stereo | engine, Android 11+ (14+ without root) |
| Microphone through the engine | your side | your side | engine |
| Voice recognition source | your side, theirs faint | your side, theirs faint | accessibility service |

Phone makers change audio drivers, so no app can promise every method on every model. That is why OpenACR tries, checks and tells.

## When the engine stops

Shizuku ends with every restart of the phone, and Android ends everything started through debugging when debugging is switched off. Without the engine,
Android mutes the microphone of every ordinary app during calls. So within seconds:

- The accessibility service of OpenACR **stands in**. The engine gave the app the right to switch it on by itself. Calls are noticed and have at least your
  side. It is switched off again when the engine is back. *Repair itself* on the engine page turns this off.
- A notification says that the engine is off, why, and what brings it back.
- During a call the engine is started again and again. As soon as it is there, the same recording goes on with both sides.
- If not a single sound arrives during a call, OpenACR says so while the call is still running.

With Shizuku it is worth pairing OpenACR directly as well. Then it starts its engine by itself after a restart.

## Without the engine

OpenACR also works with nothing but its accessibility service, the way Cube ACR does without its helper. It then hears calls through the microphone: your
own voice well, the other person only as far as the microphone picks them up. A loudspeaker helps (*Settings › Sound*). On Android 8 and 9 the phone
line itself is tried first, because some phones still allow it.

If the engine cannot be started one way, OpenACR tries the other ways that were set up before. If none works at the start of a call, it records through the
microphone at once and changes over as soon as the engine is there, in the same recording.

## Nothing phones

We found no single published cause for call recorders failing on Nothing and CMF phones, and had none to test on. What reports of phones with the same
chips describe is a phone line that delivers pure silence in mono, or only at one sample rate, downlink sound that is missing on some MediaTek
models, and Wi-Fi Calling, which never touches the phone line. OpenACR therefore also opens the line in stereo and at other rates, treats a nearly silent line as dead, and falls back to downlink plus
microphone while the call is running. On these phones, set the battery use of OpenACR to *Unrestricted*, and do not run the phone's own call recorder at
the same time. Reports from owners are welcome.

## Known limits

- After a restart, nothing is recorded until the phone was unlocked once. Android keeps app storage encrypted until then.
- On Android 11 and later the paired engine needs Wi-Fi once after each restart. Any network will do, also one without internet. Until then the
  accessibility service records.
- Android 8 to 10 has no wireless debugging on the phone itself. There the engine needs root, or Shizuku started from a computer.
- Phone calls over Wi-Fi need Android 14 for both sides, or root. Before that, Android does not let the shell hear app sound.
- Two calls in apps that follow each other within a second and a half become one recording.
- Banking or "advanced protection" modes that forbid accessibility services or debugging also forbid recording.

## Trying a phone without installing anything

The debug build contains a small tool that runs only the capture part and prints how loud both sides are:

```sh
adb push app/build/outputs/apk/debug/app-debug.apk /data/local/tmp/probe.apk
adb shell CLASSPATH=/data/local/tmp/probe.apk app_process / com.riyadm.openacr.priv.EngineProbe line_split 12
```
