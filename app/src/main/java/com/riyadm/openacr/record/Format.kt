package com.riyadm.openacr.record

import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

/** Output formats. [rate] is 0 when the best rate for the call type is chosen automatically. */
enum class Format(
    val id: String, val ext: String, val codec: String, val mime: String,
    val rate: Int, val bitratePerChannel: Int, val stereo: Boolean, val minSdk: Int = 26,
) {
    AUTO("auto", "m4a", MediaFormat.MIMETYPE_AUDIO_AAC, "audio/mp4", 0, 0, true),
    M4A_SMALL("m4a_small", "m4a", MediaFormat.MIMETYPE_AUDIO_AAC, "audio/mp4", 16000, 20000, true),
    M4A("m4a", "m4a", MediaFormat.MIMETYPE_AUDIO_AAC, "audio/mp4", 16000, 32000, true),
    M4A_HIGH("m4a_high", "m4a", MediaFormat.MIMETYPE_AUDIO_AAC, "audio/mp4", 48000, 64000, true),
    OPUS("opus", "ogg", MediaFormat.MIMETYPE_AUDIO_OPUS, "audio/ogg", 16000, 16000, true, Build.VERSION_CODES.Q),
    AMR("amr", "amr", MediaFormat.MIMETYPE_AUDIO_AMR_NB, "audio/amr", 8000, 12200, false),
    FLAC("flac", "flac", MediaFormat.MIMETYPE_AUDIO_FLAC, "audio/flac", 16000, 0, true),
    WAV("wav", "wav", "audio/raw", "audio/x-wav", 16000, 0, true);

    /** Whether two pieces, encoded one after the other, make a valid file together. FLAC numbers its frames. */
    val joins get() = this != FLAC
    val lossless get() = this == FLAC || this == WAV

    companion object {
        const val PCM = "audio/raw"
        fun of(id: String?) = entries.firstOrNull { it.id == id } ?: AUTO

        /** Formats this phone can really produce. */
        val supported: List<Format> by lazy {
            val encoders = runCatching {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }.flatMap { it.supportedTypes.map(String::lowercase) }.toSet()
            }.getOrDefault(emptySet())
            entries.filter { Build.VERSION.SDK_INT >= it.minSdk && (it.codec == PCM || it.codec.lowercase() in encoders) }.ifEmpty { listOf(WAV) }
        }
    }
}
