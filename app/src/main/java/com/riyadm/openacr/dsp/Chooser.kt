package com.riyadm.openacr.dsp

/**
 * Picks the voices out of everything that is heard at once.
 *
 * A call can run over the phone line, or over the internet even though it looks like a phone call (Wi-Fi Calling), and
 * it can change from one to the other while people talk. No setting tells reliably. So the engine listens to all places
 * at the same time, and this decides from one moment to the next which of them carries a voice. Nothing has to be guessed
 * beforehand, and nothing is lost while finding out.
 *
 * In: four lanes, your side of the line, their side of the line, the sound of apps, the microphone. Out: you, them.
 */
class Chooser(private val rate: Int) {
    private inner class Lane {
        private val meter = SpeechMeter()
        private val shape = FloatArray(SHAPE)
        private var at = 0
        var zeroMs = 0L
        var quietMs = 1_000_000L
        var speaking = false
        var rms = 0f

        fun add(four: ShortArray, n: Int, lane: Int, ms: Int) {
            val b = measure(four, n, lane, 4)
            rms = b.rms
            if (b.peak <= NOTHING) zeroMs += ms else zeroMs = 0
            speaking = meter.add(b, ms) && b.peak > 150
            if (speaking) quietMs = 0 else quietMs += ms
            // The outline of the last three seconds in steps of 20 ms, to recognise the same voice elsewhere.
            val step = rate / 50
            var from = 0
            while (from + step <= n) { var e = 0f; for (k in from until from + step step 4) { val v = four[k * 4 + lane].toFloat(); e += v * v }; shape[at++ % SHAPE] = kotlin.math.sqrt(e / (step / 4)); from += step }
        }

        /** How much the outline of [o] looks like this one, 0 to 1, if one may be up to 300 ms late. */
        fun likeness(o: Lane): Float {
            if (at < SHAPE || o.at < SHAPE) return 0f
            var best = 0f
            for (lag in -LAGS..LAGS) {
                var x = 0f; var y = 0f; var xx = 0f; var yy = 0f; var xy = 0f
                val n = SHAPE - 2 * LAGS
                for (i in LAGS until SHAPE - LAGS) { val a = shape[(at + i) % SHAPE]; val b = o.shape[(o.at + i + lag) % SHAPE]; x += a; y += b; xx += a * a; yy += b * b; xy += a * b }
                val d = (xx - x * x / n) * (yy - y * y / n)
                if (d > 1f) best = maxOf(best, (xy - x * y / n) / kotlin.math.sqrt(d))
            }
            return best
        }
    }

    private var up = Lane()
    private var down = Lane()
    private val app = Lane()
    private val mic = Lane()
    private val gain = FloatArray(4)
    /** The same voice comes in on the line and in app sound, so only one of them may be used at a time. */
    private var same = false
    private var compareIn = 0
    /** How often your side of the line had your voice when the microphone heard you, lately. */
    private var hits = 0f
    private var misses = 0f
    private var missedMs = 0L
    private var useMic = true
    /** How loud you usually are at the microphone. What it hears of the other person is quieter. */
    private var yourLevel = 0f
    private var twinTimes = 0

    /** Both sides of the line carry the same sound, as some phones do when both are opened. */
    @Volatile var twins = false
        private set

    /** The line is open in a way that has both voices in one. */
    @Volatile var mixedLine = false
    /** Nothing but the microphone is open. */
    @Volatile var micOnly = false
    /** The audio mode says that the call runs over the internet. Only used to break a tie. */
    @Volatile var overNet = false

    /** How long the other person was heard in the sound of apps, and on the line. */
    @Volatile var themAppMs = 0L
        private set
    @Volatile var themLineMs = 0L
        private set
    /** Whether the two channels are two different sides at the moment. */
    @Volatile var split = true
        private set
    /** For how long their side of the line has been exactly silent. */
    val lineZeroMs get() = down.zeroMs
    val micZeroMs get() = mic.zeroMs
    val needsMic get() = useMic
    val themAlive get() = app.zeroMs < 1500 || down.zeroMs < 1500

    init { app.zeroMs = 100_000; down.zeroMs = 100_000 }

    /** The line was opened again or in another way. What was known about it no longer counts. */
    @Synchronized
    fun lineChanged() { up = Lane(); down = Lane().apply { zeroMs = 100_000 }; same = false; hits = 0f; misses = 0f; missedMs = 0; twins = false; twinTimes = 0 }

    /** @param four interleaved lanes. @return interleaved you and them */
    @Synchronized
    fun pick(four: ShortArray): ShortArray {
        val n = four.size / 4
        val ms = n * 1000 / rate
        up.add(four, n, UP, ms); down.add(four, n, DOWN, ms); app.add(four, n, APP, ms); mic.add(four, n, MIC, ms)
        chooseMe(ms)
        val to = FloatArray(4)
        to[UP] = if (useMic) 0f else 1f
        to[MIC] = 1f - to[UP]
        // Both places are used together, because one without a voice adds nothing. Only a voice that comes twice is kept once.
        compareTheirs(ms)
        val first = if (overNet) app else down
        val second = if (overNet) down else app
        to[DOWN] = if (same && (if (second === down) first.quietMs < 250 else first.quietMs >= 250 && app.speaking)) 0f else 1f
        to[APP] = if (same && (if (second === app) first.quietMs < 250 else first.quietMs >= 250 && down.speaking)) 0f else 1f
        if (app.speaking && to[APP] > 0f) themAppMs += ms else if (down.speaking && to[DOWN] > 0f) themLineMs += ms
        split = !micOnly && !((mixedLine || twins) && !useMic && app.zeroMs > 1500)
        val ramp = minOf(n, rate / 125)
        val out = ShortArray(n * 2)
        for (i in 0 until n) {
            fun g(l: Int) = if (i >= ramp) to[l] else gain[l] + (to[l] - gain[l]) * i / ramp
            val me = four[i * 4 + UP] * g(UP) + four[i * 4 + MIC] * g(MIC)
            val them = if (micOnly) me else four[i * 4 + DOWN] * g(DOWN) + four[i * 4 + APP] * g(APP)
            out[i * 2] = me.toInt().coerceIn(-32768, 32767).toShort()
            out[i * 2 + 1] = them.toInt().coerceIn(-32768, 32767).toShort()
        }
        to.copyInto(gain)
        return out
    }

    private fun compareTheirs(ms: Int) {
        compareIn -= ms
        if (compareIn > 0) return
        compareIn = 500
        if (!mixedLine && !twins) {
            // An echo looks alike too, but it is much quieter.
            val level = if (down.rms > 1f) up.rms / down.rms else 0f
            if (up.quietMs < 1000 && down.quietMs < 1000 && up.likeness(down) > 0.93f) { if (level in 0.6f..1.6f || up.rms + down.rms < 20f) twinTimes++ } else if (up.quietMs < 1000 || down.quietMs < 1000) twinTimes = 0
            if (twinTimes >= 3) twins = true
        }
        val both = app.quietMs < 1000 && down.quietMs < 1000
        if (both) same = app.likeness(down) > 0.75f else if (app.quietMs > 5000 || down.quietMs > 5000) same = false
    }

    /** Your side of the line is the cleaner one, the microphone the one that never fails. So the line has to earn its place. */
    private fun chooseMe(ms: Int) {
        val fade = 0.995f
        hits *= fade; misses *= fade
        // Shortly after the other person spoke, the microphone may still hear them.
        val you = mic.speaking && down.quietMs > 400 && app.quietMs > 400
        if (you) { yourLevel = if (yourLevel == 0f) mic.rms else yourLevel * 0.95f + mic.rms * 0.05f; if (up.speaking) { hits++; missedMs = 0 } else { misses++; missedMs += ms } }
        val proven = hits >= 5 && hits > misses / 2
        // While they talk too, only a loud voice at the microphone can be yours.
        val over = mic.speaking && !you && yourLevel > 0f && mic.rms > yourLevel * 0.5f
        useMic = when {
            // One channel that may or may not have your voice in it. The microphone has it for certain.
            mixedLine || twins -> mic.zeroMs < 1500
            up.speaking -> false
            // You are talking and the line does not have it. One that worked so far gets a moment, any other none.
            you -> !(proven && up.zeroMs < 300 && missedMs < 1000)
            over && up.zeroMs >= 300 -> true
            useMic -> !(proven && up.zeroMs == 0L && mic.quietMs > 1000)
            else -> !proven && up.zeroMs > 1500
        }
    }

    companion object {
        const val UP = 0
        const val DOWN = 1
        const val APP = 2
        const val MIC = 3
        private const val NOTHING = 2
        private const val SHAPE = 150
        private const val LAGS = 15
    }
}
