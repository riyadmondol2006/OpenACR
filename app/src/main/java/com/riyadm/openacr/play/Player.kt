package com.riyadm.openacr.play

import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player.Listener
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.riyadm.openacr.Graph
import com.riyadm.openacr.audioManager
import com.riyadm.openacr.data.Recording
import com.riyadm.openacr.ui.title
import com.riyadm.openacr.util.Notifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer

/** Sets how loud each side of a call is, and whether both sides are heard in both ears. */
@OptIn(UnstableApi::class)
class SideMixer : BaseAudioProcessor() {
    @Volatile var me = 1f
    @Volatile var them = 1f
    @Volatile var separate = false
    /** True for files that really hold one side per channel. */
    @Volatile var split = false

    override fun onConfigure(f: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (f.encoding != C.ENCODING_PCM_16BIT) throw AudioProcessor.UnhandledAudioFormatException(f)
        return if (f.channelCount <= 2) f else AudioProcessor.AudioFormat.NOT_SET
    }

    override fun queueInput(input: ByteBuffer) {
        val out = replaceOutputBuffer(input.remaining())
        if (inputAudioFormat.channelCount == 1) while (input.remaining() >= 2) out.putShort(clip(input.short * them))
        else while (input.remaining() >= 4) {
            val l = input.short * (if (split) me else them)
            val r = input.short * them
            if (split && !separate) { val m = clip(l + r); out.putShort(m); out.putShort(m) } else { out.putShort(clip(l)); out.putShort(clip(r)) }
        }
        input.position(input.limit())
        out.flip()
    }

    private fun clip(v: Float) = v.toInt().coerceIn(-32768, 32767).toShort()
}

enum class Output { AUTO, SPEAKER, EARPIECE, HEADSET, BLUETOOTH }

data class PlayState(val id: Long = 0, val playing: Boolean = false, val position: Long = 0, val duration: Long = 0, val speed: Float = 1f, val error: Boolean = false)

/** Plays one recording at a time and keeps playing when the app is left, if the user wants that. */
@OptIn(UnstableApi::class)
class Player(private val ctx: Context) : SensorEventListener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    val mixer = SideMixer()
    private var exo: ExoPlayer? = null
    var session: MediaSession? = null
        private set
    private var ticker: Job? = null
    private val _state = MutableStateFlow(PlayState())
    val state: StateFlow<PlayState> = _state
    val output = MutableStateFlow(Output.AUTO)
    private var near = false
    private var sensing = false

    private fun player(): ExoPlayer = exo ?: run {
        val factory = object : DefaultRenderersFactory(ctx) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink = DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf(mixer)).build()
        }
        ExoPlayer.Builder(ctx, factory, DefaultMediaSourceFactory(ctx, DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true))).setHandleAudioBecomingNoisy(true).setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true).build().also { p ->
                exo = p
                p.skipSilenceEnabled = Graph.prefs.skipSilence.value
                p.setPlaybackSpeed(Graph.prefs.speed.value)
                p.addListener(object : Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) { publish(); if (isPlaying) tick() else ticker?.cancel(); sense(isPlaying) }
                    override fun onPlaybackStateChanged(s: Int) { if (s == androidx.media3.common.Player.STATE_ENDED) { p.pause(); p.seekTo(0) }; publish() }
                    override fun onPositionDiscontinuity(a: androidx.media3.common.Player.PositionInfo, b: androidx.media3.common.Player.PositionInfo, r: Int) = publish()
                    override fun onPlayerError(e: PlaybackException) { _state.value = _state.value.copy(playing = false, error = true) }
                })
                session = MediaSession.Builder(ctx, p).setSessionActivity(Notifications.open(ctx, "playing")).build()
            }
    }

    private fun publish() { val p = exo ?: return; _state.value = _state.value.copy(playing = p.isPlaying, position = p.currentPosition, duration = p.duration.takeIf { it > 0 } ?: _state.value.duration, speed = p.playbackParameters.speed) }

    private fun tick() { ticker?.cancel(); ticker = scope.launch { while (isActive) { if (_state.subscriptionCount.value > 0) publish(); delay(100) } } }

    fun load(r: Recording, play: Boolean, at: Long = 0) {
        val p = player()
        if (_state.value.id != r.id || _state.value.error) {
            mixer.split = r.channels == 2
            mixer.me = 1f; mixer.them = 1f
            _state.value = PlayState(r.id, duration = r.durationMs, speed = p.playbackParameters.speed)
            // Opening another recording to look at it must not play it.
            if (!play) p.pause()
            p.setMediaItem(MediaItem.Builder().setUri(r.uri.toUri()).setMediaId(r.id.toString()).setMediaMetadata(MediaMetadata.Builder().setTitle(title(ctx, r.kind, r.name, r.number, r.appPackage)).setArtist("OpenACR").build()).build())
            p.prepare()
        }
        if (at > 0) p.seekTo(at)
        if (play) resume()
    }

    fun resume() {
        val p = exo ?: return
        if (_state.value.error || p.playbackState == androidx.media3.common.Player.STATE_IDLE) { _state.value = _state.value.copy(error = false); p.prepare() }
        route(); p.play(); if (Graph.prefs.backgroundPlay.value) runCatching { ctx.startService(Intent(ctx, PlaybackService::class.java)) }
    }
    fun pause() { exo?.pause() }
    fun toggle() { if (_state.value.playing) pause() else resume() }
    fun seek(ms: Long) { exo?.seekTo(ms.coerceIn(0, _state.value.duration.coerceAtLeast(0))); publish() }
    fun skip(ms: Long) = seek((exo?.currentPosition ?: 0) + ms)
    fun speed(v: Float) { Graph.prefs.speed.value = v; exo?.setPlaybackSpeed(v); publish() }
    fun skipSilence(on: Boolean) { Graph.prefs.skipSilence.value = on; exo?.skipSilenceEnabled = on }

    /** Called when the app is left. */
    fun left() { if (!Graph.prefs.backgroundPlay.value) pause() }

    fun close() {
        ticker?.cancel(); sense(false)
        ctx.stopService(Intent(ctx, PlaybackService::class.java))
        session?.release(); session = null
        exo?.release(); exo = null
        _state.value = PlayState()
    }

    // Where the sound goes

    fun outputs(): List<Output> = buildList {
        add(Output.AUTO); add(Output.SPEAKER)
        if (device(Output.EARPIECE) != null) add(Output.EARPIECE)
        if (device(Output.HEADSET) != null) add(Output.HEADSET)
        if (device(Output.BLUETOOTH) != null) add(Output.BLUETOOTH)
    }

    private fun device(o: Output): AudioDeviceInfo? {
        val all = ctx.audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val types = when (o) {
            Output.SPEAKER -> setOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            Output.EARPIECE -> setOf(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
            Output.HEADSET -> setOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET)
            Output.BLUETOOTH -> setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 26, 27)
            Output.AUTO -> return null
        }
        return all.firstOrNull { it.type in types }
    }

    fun output(o: Output) { output.value = o; route() }

    private fun route() {
        val o = output.value
        val headset = device(Output.HEADSET) != null || device(Output.BLUETOOTH) != null
        exo?.setPreferredAudioDevice(device(if (o == Output.AUTO && near && !headset) Output.EARPIECE else o))
    }

    /** Holding the phone to the ear moves the sound to the earpiece. */
    private fun sense(on: Boolean) {
        val want = on && !Graph.prefs.proximityOff.value
        if (want == sensing) return
        sensing = want
        val sm = ctx.getSystemService(SensorManager::class.java)
        if (want) sm.getDefaultSensor(Sensor.TYPE_PROXIMITY)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) } else { sm.unregisterListener(this); if (near) { near = false; route() } }
    }

    override fun onSensorChanged(e: SensorEvent) { val n = e.values[0] < minOf(e.sensor.maximumRange, 5f); if (n != near) { near = n; route() } }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

/** Shows the media controls while playing in the background. */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    override fun onCreate() { super.onCreate(); Graph.player.session?.let { addSession(it) } ?: stopSelf() }
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = if (controllerInfo.isTrusted || controllerInfo.packageName == packageName) Graph.player.session else null
    override fun onTaskRemoved(rootIntent: Intent?) { if (!Graph.player.state.value.playing) stopSelf() }
}
