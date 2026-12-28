package com.riyadm.openacr.record

/** The ways audio can be captured. Which ones work differs per phone, so the app tries and remembers. */
enum class Rung(val id: String, val shell: Boolean, val phone: Boolean, val voip: Boolean, val split: Boolean, val hearsThem: Boolean) {
    /** Both directions straight from the phone line, each on its own channel. */
    LINE_SPLIT("line_split", true, true, false, true, true),
    /** Their voice from the phone line, yours from the microphone. */
    LINE_AND_MIC("line_mic", true, true, false, true, true),
    /** The phone line opened once in stereo. Some Qualcomm phones only deliver sound this way. */
    LINE_STEREO("line_stereo", true, true, false, true, true),
    /** The phone line as one mixed channel. */
    LINE_MIX("line_mix", true, true, false, false, true),
    /** Their voice from the calling app's own playback, yours from the microphone. */
    APP_AND_MIC("app_mic", true, false, true, true, true),
    /** The same, also for apps that play the voice as ordinary media. */
    APP_WIDE_AND_MIC("app_wide", true, false, true, true, true),
    /** Microphone only, but never muted by the system. */
    SHELL_MIC("shell_mic", true, true, true, false, false),

    VOICE_RECOGNITION("vr", false, true, true, false, false),
    VOICE_COMMUNICATION("vc", false, true, true, false, false),
    /** Works for apps on Android 9 and older, and hears both sides there. */
    VOICE_CALL("call", false, true, false, false, true),
    MIC("mic", false, true, true, false, false),
    UNPROCESSED("raw", false, true, true, false, false);

    companion object {
        fun of(id: String?) = entries.firstOrNull { it.id == id }
    }
}
