package com.riyadm.openacr.priv

import android.media.AudioManager
import android.os.ParcelFileDescriptor
import com.riyadm.openacr.dsp.measure
import com.riyadm.openacr.record.Finalizer
import com.riyadm.openacr.record.Rung
import org.json.JSONObject
import java.io.File
import kotlin.system.exitProcess

/**
 * Runs the capture part of the engine by itself, for trying a phone without installing anything:
 *
 *     adb push app-debug.apk /data/local/tmp/probe.apk
 *     adb shell CLASSPATH=/data/local/tmp/probe.apk app_process / com.riyadm.openacr.priv.EngineProbe line_split 12
 *
 * Prints how loud both sides are every half second, and writes /data/local/tmp/probe.wav.
 */
object EngineProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val rungs = args[0].split(',').map { Rung.of(it) ?: error("no method $it") }
        val seconds = args.getOrNull(1)?.toInt() ?: 10
        @Suppress("DEPRECATION") android.os.Looper.prepareMainLooper()
        val ctx = ShellEnv.init()
        val am = ctx.getSystemService(AudioManager::class.java)
        val (read, write) = ParcelFileDescriptor.createPipe()
        val rate = 16000
        val c = Capture(Sources(ctx), "probe", rungs[0], rate, 0, rungs[0].line, { am.mode == AudioManager.MODE_IN_COMMUNICATION }, { am.isMicrophoneMute }, ParcelFileDescriptor.AutoCloseOutputStream(write), File("/data/local/tmp"), { false }) {}
        println("mode ${am.mode}")
        // Goes through the given methods, the way the app does while it looks for the best one.
        if (rungs.size > 1) Thread { for (r in rungs.drop(1)) { Thread.sleep(seconds * 1000L / rungs.size); runCatching { c.switch(r, 0) }.onFailure { println("${r.id}: ${it.message}") } } }.start()
        Thread { Thread.sleep(seconds * 1000L); c.stop() }.start()
        val s = Wire.stream(ParcelFileDescriptor.AutoCloseInputStream(read))
        val wav = Finalizer.WavWriter(File("/data/local/tmp/probe.wav"), rate, 2)
        val me = ArrayList<Int>(); val them = ArrayList<Int>()
        var info = ""
        while (true) {
            val f = Wire.read(s) ?: break
            if (f.type == Wire.INFO) { val j = JSONObject(f.text()); val t = "${j.optString("rung")}: ${j.optString("inputs")} split=${j.optBoolean("split")} dead=${j.optBoolean("dead")}"; if (t != info) println(t); info = t; continue }
            val pcm = f.samples(); val n = pcm.size / 2
            wav.write(0, f.data); me += measure(pcm, n, 0, 2).rms.toInt(); them += measure(pcm, n, 1, 2).rms.toInt()
        }
        wav.close()
        fun row(l: List<Int>) = l.chunked(5).joinToString(" ") { it.max().toString() }
        println("you   ${row(me)}\nthem  ${row(them)}")
        exitProcess(0)
    }
}
