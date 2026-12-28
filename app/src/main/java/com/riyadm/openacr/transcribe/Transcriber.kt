package com.riyadm.openacr.transcribe

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.riyadm.openacr.Graph
import com.riyadm.openacr.R
import com.riyadm.openacr.data.Line
import com.riyadm.openacr.data.Recording
import com.riyadm.openacr.dsp.Resampler
import com.riyadm.openacr.play.Audio
import com.riyadm.openacr.util.Http
import com.riyadm.openacr.util.Http.checked
import com.riyadm.openacr.util.Notifications
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

class ModelFile(val name: String, val url: String, val size: Long, val sha256: String?)

private const val HF = "https://huggingface.co"
private fun whisper(size: String, enc: Long, encSha: String, dec: Long, decSha: String) = "$HF/csukuangfj/sherpa-onnx-whisper-$size/resolve/main".let { b ->
    listOf(ModelFile("encoder.onnx", "$b/$size-encoder.int8.onnx", enc, encSha), ModelFile("decoder.onnx", "$b/$size-decoder.int8.onnx", dec, decSha), ModelFile("tokens.txt", "$b/$size-tokens.txt", 816_730, null))
}

/** Speech models that run on the phone. Nothing is downloaded before the user picks one, and no audio ever leaves the phone. */
enum class Model(val id: String, val label: Int, val english: Boolean, val files: List<ModelFile>) {
    MOONSHINE("moonshine", R.string.model_english, true, "$HF/csukuangfj2/sherpa-onnx-moonshine-tiny-en-quantized-2026-02-27/resolve/main".let { b ->
        listOf(ModelFile("encoder.ort", "$b/encoder_model.ort", 13_281_600, "94e90a4654fc45cdfedb77c4c08e1739f48862998e58fada384b25118134f221"), ModelFile("decoder.ort", "$b/decoder_model_merged.ort", 30_412_256, "cf524c4862d36e9e5ab032eddc73637efd822d70e868ac575cf1a46e1e4708a0"), ModelFile("tokens.txt", "$b/tokens.txt", 549_350, null))
    }),
    TINY("whisper-tiny", R.string.model_fast, false, whisper("tiny", 12_937_772, "d24fb083ae3b1041fc24e97971d60e280c9342201fbb67b0ab428a8b4a51a434", 89_855_401, "d2fece8dd42771f1df975c6c0445770d0c292bf7547c2cae04a6c0cc57540925")),
    BASE("whisper-base", R.string.model_balanced, false, whisper("base", 29_120_534, "0b8fb1304b6109976038efff5ace81720e00386f3ff6b54ee8c75291ca0a1e11", 130_672_026, "9759d217388a01b3a4c7c15533201067b48ae819c4daafc8624e64b9409dc02d")),
    SMALL("whisper-small", R.string.model_best, false, whisper("small", 112_442_483, "4cbe7b22fa9026b843b60a68640c747de05bafb1a11b57edc0e66c232d9f33a9", 262_226_114, "acad50b5c782696e91b55914cc5ab4f756f1532f76e22aa6fc615f39fb69a8ee"));

    val bytes get() = files.sumOf { it.size }
    companion object { fun of(id: String) = entries.firstOrNull { it.id == id } }
}

class Transcriber(private val ctx: Context) {
    private val dir = File(ctx.noBackupFilesDir, "speech")
    private val vad = ModelFile("silero_vad.onnx", "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx", 643_854, null)
    private fun folder(m: Model) = File(dir, m.id)

    /** Share of the running download, or null. */
    val loading = MutableStateFlow<Pair<Model, Float>?>(null)
    /** Recording being written down now, and how far it is. */
    val working = MutableStateFlow<Pair<Long, Float>?>(null)

    fun installed(m: Model) = m.files.all { File(folder(m), it.name).length() > 0 } && File(dir, vad.name).exists()
    val current get() = Model.of(Graph.prefs.speechModel.value)?.takeIf { installed(it) }

    suspend fun download(m: Model) = withContext(Dispatchers.IO) {
        if (loading.value != null) return@withContext
        loading.value = m to 0f
        try {
            if (dir.usableSpace.let { it > 0 && it < m.bytes + 200_000_000 }) throw IOException(ctx.getString(R.string.no_space))
            folder(m).mkdirs()
            var before = 0L
            for (f in m.files + vad) {
                val to = if (f === vad) File(dir, f.name) else File(folder(m), f.name)
                if (!to.exists()) fetch(f, to) { loading.value = m to ((before + it).toFloat() / m.bytes).coerceAtMost(1f) }
                before += f.size
            }
            Graph.prefs.speechModel.value = m.id
        } finally { loading.value = null }
    }

    private suspend fun fetch(f: ModelFile, to: File, step: (Long) -> Unit) {
        val part = File(to.path + ".part")
        val sha = MessageDigest.getInstance("SHA-256")
        try {
            Http.client.newCall(Request.Builder().url(f.url).build()).execute().use { r ->
                r.checked()
                part.outputStream().use { o ->
                    val i = r.body.byteStream(); val b = ByteArray(128 * 1024); var n = 0L
                    while (true) { coroutineContext.ensureActive(); val k = i.read(b); if (k < 0) break; o.write(b, 0, k); sha.update(b, 0, k); n += k; step(n) }
                }
            }
            if (f.sha256 != null && sha.digest().joinToString("") { "%02x".format(it) } != f.sha256) throw IOException("The download is damaged")
            if (!part.renameTo(to)) throw IOException("Cannot save the model")
        } finally { part.delete() }
    }

    fun remove(m: Model) { folder(m).deleteRecursively(); if (Graph.prefs.speechModel.value == m.id) Graph.prefs.speechModel.value = "" }

    fun enqueue(ids: List<Long>, waitForCharger: Boolean = false) {
        if (ids.isEmpty() || current == null) return
        val r = OneTimeWorkRequestBuilder<TranscribeWorker>().setInputData(workDataOf("ids" to ids.take(1000).toLongArray())).setConstraints(Constraints(requiresCharging = waitForCharger)).build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(if (waitForCharger) "speech-idle" else "speech", ExistingWorkPolicy.APPEND_OR_REPLACE, r)
    }

    fun cancel() { WorkManager.getInstance(ctx).cancelUniqueWork("speech") }

    private fun recognizer(m: Model): OfflineRecognizer {
        val d = folder(m).path
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
        val model = if (m == Model.MOONSHINE) OfflineModelConfig(moonshine = OfflineMoonshineModelConfig(encoder = "$d/encoder.ort", mergedDecoder = "$d/decoder.ort"), tokens = "$d/tokens.txt", numThreads = threads)
        else OfflineModelConfig(whisper = OfflineWhisperModelConfig(encoder = "$d/encoder.onnx", decoder = "$d/decoder.onnx", language = Graph.prefs.speechLanguage.value, task = "transcribe", tailPaddings = 1000), tokens = "$d/tokens.txt", modelType = "whisper", numThreads = threads)
        return OfflineRecognizer(assetManager = null, config = OfflineRecognizerConfig(modelConfig = model))
    }

    /** Writes a recording down. With one side per channel every line also knows who said it. */
    suspend fun transcribe(r: Recording) = withContext(Dispatchers.Default) {
        val m = current ?: throw IOException(ctx.getString(R.string.no_model))
        val rec = recognizer(m)
        val lines = ArrayList<Line>()
        try {
            working.value = r.id to 0f
            val sides = if (r.channels == 2) listOf(0, 1) else listOf(-1)
            for ((n, side) in sides.withIndex()) {
                val v = Vad(null, VadModelConfig(sileroVadModelConfig = SileroVadModelConfig(model = File(dir, vad.name).path, threshold = 0.45f, minSilenceDuration = 0.4f, minSpeechDuration = 0.2f, maxSpeechDuration = 20f), sampleRate = 16000, numThreads = 1))
                try {
                    var rs: Resampler? = null
                    val window = FloatArray(512)
                    var fill = 0
                    val job = coroutineContext
                    fun drain() {
                        while (!v.empty()) {
                            val seg = v.front()
                            val s = rec.createStream()
                            s.acceptWaveform(seg.samples, 16000)
                            rec.decode(s)
                            val text = rec.getResult(s).text.trim()
                            s.release()
                            if (text.isNotEmpty() && text.any { it.isLetterOrDigit() }) lines += Line(recordingId = r.id, startMs = seg.start * 1000L / 16000, endMs = (seg.start + seg.samples.size) * 1000L / 16000, side = side, text = text)
                            v.pop()
                        }
                    }
                    Audio.decode(r.uri) { pcm, rate, ch, at ->
                        job.ensureActive()
                        val frames = pcm.size / ch
                        val one = if (ch == 1) pcm else if (side >= 0) ShortArray(frames) { pcm[it * ch + side] } else ShortArray(frames) { ((pcm[it * ch] + pcm[it * ch + 1]) / 2).toShort() }
                        for (x in (rs ?: Resampler(rate, 16000).also { rs = it }).process(one)) { window[fill++] = x / 32768f; if (fill == 512) { v.acceptWaveform(window); fill = 0; drain() } }
                        if (r.durationMs > 0) working.value = r.id to ((n + at.toFloat() / r.durationMs) / sides.size).coerceIn(0f, 1f)
                        true
                    }
                    v.flush()
                    drain()
                } finally { v.release() }
            }
            Graph.db.recordings().transcript(r.id, lines.sortedBy { it.startMs })
        } finally { rec.release(); working.value = null }
    }
}

class TranscribeWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        runCatching { setForeground(info()) }
        for (id in inputData.getLongArray("ids") ?: longArrayOf()) {
            val r = Graph.db.recordings().get(id) ?: continue
            if (r.transcribed || r.deletedAt > 0) continue
            // A call in progress needs the processor more.
            while (Graph.recorder.active) kotlinx.coroutines.delay(5000)
            // A phone that keeps stopping this job would otherwise begin the same long call again and again.
            if (runAttemptCount > 3) { Graph.log.add("error", "Transcript given up: the phone kept stopping it", id); continue }
            try { Graph.transcriber.transcribe(r) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { Graph.log.add("error", "Transcript failed: ${e.message}", id) }
        }
        return Result.success()
    }

    private fun info(): ForegroundInfo {
        val n = Notifications.builder(applicationContext, Notifications.WORK).setContentTitle(applicationContext.getString(R.string.transcribing)).setOngoing(true).setSilent(true).setProgress(0, 0, true)
            .addAction(NotificationCompat.Action(R.drawable.ic_stop, applicationContext.getString(R.string.cancel), WorkManager.getInstance(applicationContext).createCancelPendingIntent(id))).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(Notifications.ID_TRANSCRIBE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(Notifications.ID_TRANSCRIBE, n)
    }
}
