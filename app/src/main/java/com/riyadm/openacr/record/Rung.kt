package com.riyadm.openacr.record

/**
 * The ways audio can be captured. Which ones work differs per phone, so the app tries and remembers.
 *
 * With the engine, those for the phone line also listen to app sound and to the microphone at the same time, because a
 * phone call may run over Wi-Fi. They differ in how the line is opened.
 */
enum class Rung(val id: String, val shell: Boolean, val phone: Boolean, val voip: Boolean, val split: Boolean, val hearsThem: Boolean) {
    /** Both directions straight from the phone line, each on its own channel. */
    LINE_SPLIT("line_split", true, true, false, true, true),
    /** Their voice from the phone line, yours from the microphone. */
    LINE_AND_MIC("line_mic", true, true, false, true, true),
    /** The phone line opened once in stereo. Some Qualcomm phones only deliver sound this way. */
    LINE_STEREO("line_stereo", true, true, false, true, true),
    /** The phone line as one mixed channel. */
    LINE_MIX("line_mix", true, true, false, false, true),
    /** The phone line and nothing next to it, for phones that cannot do both. */
    LINE_ALONE("line_alone", true, true, false, false, true),
    /** Their voice from the calling app's own playback, yours from the microphone. Also a phone call over Wi-Fi sounds this way. */
    APP_AND_MIC("app_mic", true, true, true, true, true),
    /** The same, also for apps that play the voice as ordinary media. */
    APP_WIDE_AND_MIC("app_wide", true, true, true, true, true),
    /** Microphone only, but never muted by the system. */
    SHELL_MIC("shell_mic", true, true, true, false, false),

    VOICE_RECOGNITION("vr", false, true, true, false, false),
    VOICE_COMMUNICATION("vc", false, true, true, false, false),
    /** Works for apps on Android 9 and older, and hears both sides there. */
    VOICE_CALL("call", false, true, false, false, true),
    MIC("mic", false, true, true, false, false),
    UNPROCESSED("raw", false, true, true, false, false);

    /** Listens to the phone line through the engine. */
    val line get() = shell && phone && !voip
    /** Keeps the microphone and app sound open, so changing to it interrupts nothing. */
    val smooth get() = shell && hearsThem && this != LINE_ALONE

    /** How well a method for the phone line keeps the two voices apart. */
    val quality get() = when (this) { LINE_SPLIT -> 3; LINE_AND_MIC -> 2; LINE_STEREO -> 1; else -> 0 }

    companion object {
        fun of(id: String?) = entries.firstOrNull { it.id == id }
    }
}
