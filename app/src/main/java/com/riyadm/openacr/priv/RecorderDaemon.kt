package com.riyadm.openacr.priv

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.telecom.TelecomManager
import android.util.Log
import com.riyadm.openacr.record.Rung
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * The part of OpenACR that runs with the rights of the Android shell. It captures call audio, tells the app when a
 * call starts, and wakes the app if the phone put it to sleep. It answers only to the app it was started for.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
class RecorderDaemon(private val pkg: String, private val appUid: Int, private val version: Int) : IRecorderDaemon.Stub() {
    private val ctx: Context = ShellEnv.init()
    private val main = Handler(Looper.getMainLooper())
    private val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val sources = Sources(ctx)
    /** Other apps may look into the shell's folder, so this one is closed to everybody else. One per installation, for phones with several users. */
    private val spoolDir = File("/data/local/tmp/openacr-$appUid").apply { mkdirs(); runCatching { Os.chmod(path, 448) /* 0700 */; if (Process.myUid() == 0) Os.chown(path, SHELL_UID, SHELL_UID) }.onFailure { Log.w(ShellEnv.TAG, "spool folder", it) } }
    private val startLock = Any()
    private var capture: Capture? = null
    private var client: IBinder? = null
    private var callback: IDaemonCallback? = null
    private var mode = AudioManager.MODE_NORMAL
    private var announcer: (() -> Unit)? = null
    private val user = appUid / 100_000

    fun begin(announce: (() -> Unit)?) {
        announcer = announce
        audio.registerAudioRecordingCallback(object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) = checkMode(audio.mode)
        }, main)
        if (Build.VERSION.SDK_INT >= 31) audio.addOnModeChangedListener({ main.post(it) }) { checkMode(it) }
        else audio.registerAudioPlaybackCallback(object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) = checkMode(audio.mode)
        }, main)
        checkMode(audio.mode)
    }

    private var lastOwner: String? = null

    private fun checkMode(now: Int) {
        val owner = if (now == AudioManager.MODE_IN_COMMUNICATION) callingApp() else null
        if (now == mode && (owner == null || owner == lastOwner)) return
        mode = now
        lastOwner = owner
        val inCall = now == AudioManager.MODE_IN_CALL || now == AudioManager.MODE_IN_COMMUNICATION
        runCatching { callback?.onCallAudio(now, owner) }
        if (inCall) {
            if (!installed()) return quitForGood()
            // Carries the connection along, because an app that was force-stopped missed every announcement.
            val i = Intent(ACTION_CALL_AUDIO).setComponent(ComponentName(pkg, "$APP_NS.record.RecordingService")).putExtra("mode", now).putExtra("package", owner)
            if (announcer != null) i.putExtra("daemon", Bundle().apply { putBinder("binder", this@RecorderDaemon) })
            ShellEnv.startForegroundService(i, user)
        }
    }

    /** Whether the running call is one of the phone itself, over whichever network. */
    @SuppressLint("MissingPermission")
    private fun phoneCall() = runCatching { ctx.getSystemService(TelecomManager::class.java).isInManagedCall }.getOrDefault(false) || audio.mode == AudioManager.MODE_IN_CALL

    private fun inCall() = audio.mode.let { it == AudioManager.MODE_IN_CALL || it == AudioManager.MODE_IN_COMMUNICATION }

    /** The app that is holding the conversation: the one using the microphone or the call speaker. */
    private fun callingApp(): String? {
        fun ours(uid: Int) = uid == Process.myUid() || uid == appUid || uid < Process.FIRST_APPLICATION_UID
        val byMic = runCatching {
            audio.activeRecordingConfigurations.filter { it.clientAudioSource != HOTWORD }.sortedBy { it.clientAudioSource != MediaRecorder.AudioSource.VOICE_COMMUNICATION }.firstNotNullOfOrNull { c ->
                val uid = c.javaClass.getMethod("getClientUid").invoke(c) as Int
                if (ours(uid)) null else (c.javaClass.getMethod("getClientPackageName").invoke(c) as? String)?.takeIf { it.isNotEmpty() } ?: ctx.packageManager.getPackagesForUid(uid)?.firstOrNull()
            }
        }.getOrNull()
        return byMic ?: runCatching {
            audio.activePlaybackConfigurations.filter { it.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION }.firstNotNullOfOrNull { c ->
                val uid = c.javaClass.getMethod("getClientUid").invoke(c) as Int
                if (ours(uid)) null else ctx.packageManager.getPackagesForUid(uid)?.firstOrNull()
            }
        }.getOrNull()
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        val uid = Binder.getCallingUid()
        if (uid != appUid && uid != Process.myUid() && code != TRANSACTION_destroy) throw SecurityException("not for $uid")
        // The audio system looks at who is calling. From here on that is the daemon itself, not the app.
        val token = Binder.clearCallingIdentity()
        try { return super.onTransact(code, data, reply, flags) } finally { Binder.restoreCallingIdentity(token) }
    }

    override fun version() = version
    override fun uid() = Process.myUid()

    override fun attach(token: IBinder, cb: IDaemonCallback) {
        synchronized(this) {
            client = token
            callback = cb
            token.linkToDeath({ main.post { onAppDied(token) } }, 0)
        }
        main.post { mode = AudioManager.MODE_INVALID; checkMode(audio.mode) }
    }

    private fun onAppDied(token: IBinder) {
        synchronized(this) { if (client !== token) return; client = null; callback = null }
        Log.i(ShellEnv.TAG, "app process ended")
        for (d in longArrayOf(1500, 10_000, 40_000, 120_000)) main.postDelayed({
            if (synchronized(this) { client } == null) { if (installed()) announcer?.invoke() else quitForGood() }
        }, d)
    }

    /** Asks about the app's own user, which is not always the first one on the phone. */
    private fun installed(): Boolean = try {
        val pm = ctx.packageManager
        val uid = runCatching { pm.javaClass.getMethod("getPackageUidAsUser", String::class.java, Int::class.javaPrimitiveType).invoke(pm, pkg, user) as Int }
            .getOrElse { if ((it.cause ?: it) is PackageManager.NameNotFoundException) -1 else pm.getPackageUid(pkg, 0) }
        uid == appUid || uid != -1 && user != 0
    } catch (_: PackageManager.NameNotFoundException) { false } catch (_: Exception) { true }

    private fun packageInfo(): PackageInfo {
        val pm = ctx.packageManager
        return runCatching { pm.javaClass.getMethod("getPackageInfoAsUser", String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(pm, pkg, 0, user) as PackageInfo }.getOrElse { pm.getPackageInfo(pkg, 0) }
    }

    /** The app was uninstalled: leave nothing behind. */
    private fun quitForGood() { Log.i(ShellEnv.TAG, "app is gone"); runCatching { spoolDir.deleteRecursively() }; quit() }

    override fun start(session: String, rung: String, rate: Int, nativeRate: Int): ParcelFileDescriptor = guarded {
        require(session.matches(SAFE)) { "session" }
        require(rate in 8000..48000 && nativeRate in 0..48000) { "rate" }
        synchronized(startLock) {
            stopInternal()
            val (read, write) = ParcelFileDescriptor.createPipe()
            try {
                val out = ParcelFileDescriptor.AutoCloseOutputStream(write)
                lateinit var c: Capture
                val first = Rung.of(rung) ?: error("rung")
                // Some apps call without telling the audio system. The microphone gives them away.
                val abandoned = { !inCall() && (c.orphaned || synchronized(this) { client } == null) && (c.orphanedMs > 600_000 || callingApp() == null) }
                c = Capture(sources, session, first, rate, nativeRate, first.line || phoneCall(), { audio.mode == AudioManager.MODE_IN_COMMUNICATION }, { audio.isMicrophoneMute }, out, spoolDir, { runCatching(abandoned).getOrDefault(false) }) { ended -> synchronized(this) { if (capture === ended) capture = null } }
                synchronized(this) { capture = c }
            } catch (t: Throwable) { runCatching { read.close() }; runCatching { write.close() }; throw t }
            read
        }
    }

    override fun switchRung(rung: String, nativeRate: Int) = guarded { synchronized(this) { capture }?.switch(Rung.of(rung) ?: error("rung"), nativeRate) ?: Unit }
    /** Only ends the named capture, so a call that ended cannot cut off the one that followed it. */
    override fun stop(session: String) { if (synchronized(this) { capture }?.session == session) stopInternal() }

    private fun stopInternal() { val c = synchronized(this) { capture.also { capture = null } }; c?.stop() }

    /** Only some exception types survive the trip to the app, so everything becomes one that does. */
    private fun <T> guarded(block: () -> T): T = try { block() } catch (t: Throwable) {
        Log.w(ShellEnv.TAG, "call failed", t)
        throw IllegalStateException((t.cause ?: t).let { "${it.javaClass.simpleName}: ${it.message}" })
    }

    override fun probe(): Bundle = Bundle().apply {
        putInt("uid", Process.myUid())
        putInt("sdk", Build.VERSION.SDK_INT)
        putInt("mode", audio.mode)
        for ((name, source) in listOf("uplink" to 2, "downlink" to 3, "call" to 4, "mic" to 6)) putBoolean(name, runCatching { sources.record(source, 16000).release() }.isSuccess)
        putBoolean("app", runCatching { sources.appPlayback(false).let { (r, close) -> r.release(); close() } }.onFailure { Log.w(ShellEnv.TAG, "playback", it.cause ?: it) }.isSuccess)
    }

    override fun spools(): Array<String> = spoolDir.listFiles()?.filter { it.name.endsWith(".spool") && synchronized(this) { capture } == null }?.map { it.name }?.toTypedArray() ?: emptyArray()
    override fun openSpool(name: String): ParcelFileDescriptor = guarded { ParcelFileDescriptor.open(spoolFile(name), ParcelFileDescriptor.MODE_READ_ONLY) }
    override fun dropSpool(name: String) { guarded { spoolFile(name).delete() } }

    private fun spoolFile(name: String): File { require(name.matches(SAFE)) { "name" }; return File(spoolDir, name) }

    override fun prepareApp(steps: Array<String>): Bundle = Bundle().apply { for (s in steps) putString(s, prepare(s)) }

    /** Runs a fixed command for a named step. Nothing the app sends ends up inside a command line. */
    private fun prepare(step: String): String {
        val u = user.toString()
        fun grant(p: String) = run("pm", "grant", "--user", u, pkg, "android.permission.$p")
        return when (step) {
            "permissions" -> (PERMISSIONS + if (Build.VERSION.SDK_INT >= 31) listOf("BLUETOOTH_CONNECT") else emptyList()).mapNotNull { p -> grant(p).takeIf { it.isNotEmpty() }?.let { "$p: $it" } }.joinToString("\n")
            "secure_settings" -> grant("WRITE_SECURE_SETTINGS")
            "restricted" -> run("cmd", "appops", "set", "--user", u, pkg, "ACCESS_RESTRICTED_SETTINGS", "allow")
            "notification_access" -> run("cmd", "notification", "allow_listener", "$pkg/$APP_NS.detect.CallNotificationListener", u)
            "battery" -> run("cmd", "deviceidle", "whitelist", "+$pkg")
            "overlay" -> run("cmd", "appops", "set", "--user", u, pkg, "SYSTEM_ALERT_WINDOW", "allow")
            "accessibility" -> {
                val me = "$pkg/$APP_NS.detect.CallAccessibilityService"
                val now = run("settings", "--user", u, "get", "secure", "enabled_accessibility_services").trim().takeIf { it != "null" }.orEmpty()
                val all = now.split(':').filter { it.isNotBlank() }
                if (me !in all) run("settings", "--user", u, "put", "secure", "enabled_accessibility_services", (all + me).joinToString(":"))
                run("settings", "--user", u, "put", "secure", "accessibility_enabled", "1")
            }
            else -> "unknown step"
        }
    }

    private fun run(vararg cmd: String): String = try {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(10, TimeUnit.SECONDS)) p.destroy()
        text.trim()
    } catch (t: Throwable) { t.toString() }

    override fun relaunch() = guarded {
        val info = packageInfo()
        ProcessBuilder("sh", "-c", DaemonMain.command(info.applicationInfo!!.sourceDir, pkg, appUid, DaemonMain.version(info))).start()
        Unit
    }

    override fun quit() { stopInternal(); main.postDelayed({ exitProcess(0) }, 300) }
    override fun destroy() = quit()

    companion object {
        const val ACTION_CALL_AUDIO = "com.riyadm.openacr.CALL_AUDIO"
        const val APP_NS = "com.riyadm.openacr"
        private const val SHELL_UID = 2000
        private const val HOTWORD = 1999 // the "Hey Google" listener, which never means a call
        private val SAFE = Regex("[A-Za-z0-9_-]{1,80}(\\.spool)?")
        private val PERMISSIONS = listOf("RECORD_AUDIO", "READ_PHONE_STATE", "READ_CALL_LOG", "READ_CONTACTS", "POST_NOTIFICATIONS")
    }
}
