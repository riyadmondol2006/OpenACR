package com.riyadm.openacr.priv

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.riyadm.openacr.Graph
import com.riyadm.openacr.detect.CallBrain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.util.concurrent.TimeUnit

/** Keeps the connection to the recording daemon and knows the three ways to start it. */
@SuppressLint("StaticFieldLeak") // application context only
object Privileged {
    enum class Method(val id: String) { ROOT("root"), SHIZUKU("shizuku"), ADB("adb"); companion object { fun of(id: String?) = entries.firstOrNull { it.id == id } } }

    /** What the daemon can do on this phone. */
    data class Abilities(val uid: Int, val uplink: Boolean, val downlink: Boolean, val call: Boolean, val mic: Boolean, val app: Boolean) {
        val phoneBothSides get() = call || downlink
        val voipBothSides get() = app && mic
    }

    sealed interface State {
        data object Off : State
        data class Connecting(val method: Method) : State
        data class Ready(val method: Method, val abilities: Abilities?) : State
        data class Failed(val method: Method, val reason: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Off)
    val state: StateFlow<State> = _state
    @Volatile var daemon: IRecorderDaemon? = null
        private set
    val ready get() = daemon?.asBinder()?.isBinderAlive == true

    private lateinit var ctx: Context
    lateinit var adb: AdbLink
        private set
    private val token = Binder()
    private val lock = Mutex()
    private var waiting: CompletableDeferred<IRecorderDaemon>? = null
    private var probed: Abilities? = null

    fun init(context: Context) {
        ctx = context.applicationContext
        adb = AdbLink(ctx)
        Graph.scope.launch(Dispatchers.IO) { runCatching { adb.tidy() } }
        Shizuku.addBinderReceivedListenerSticky { if (method != null && Method.SHIZUKU.id in Graph.prefs.engineKnown.value + Graph.prefs.engineMethod.value && !ready) reconnect() }
    }

    private val version by lazy { DaemonMain.version(ctx.packageManager.getPackageInfo(ctx.packageName, 0)) }

    val method get() = Method.of(Graph.prefs.engineMethod.value)

    private val callback = object : IDaemonCallback.Stub() {
        override fun onCallAudio(mode: Int, packageName: String?) { Graph.scope.launch(Dispatchers.Main) { Graph.brain.onAudioMode(mode, packageName, CallBrain.Via.DAEMON) } }
    }

    fun onBinder(d: IRecorderDaemon, via: Method?) {
        Graph.scope.launch(Dispatchers.IO) {
            try {
                // Left over from before the engine was switched off.
                if (method == null && waiting == null) { d.quit(); return@launch }
                val known = daemon
                if (known != null && ready) {
                    if (known.asBinder() === d.asBinder()) return@launch
                    // Two engines would fight over the same call. The one that is connected stays, unless it is from an older version.
                    if (Graph.recorder.active) return@launch
                    if (known.version() == version) { d.quit(); return@launch }
                }
                if (d.version() != version && !Graph.recorder.active) {
                    // The app was updated while an older daemon kept running. It starts its successor itself.
                    if (via == Method.SHIZUKU) { runCatching { d.quit() }; if (waiting == null) reconnect(); return@launch }
                    runCatching { d.relaunch() }
                    delay(7000)
                    // Should the new one not come up, the old one is still far better than none.
                    if (ready || !d.asBinder().isBinderAlive) return@launch
                }
                d.asBinder().linkToDeath({ onDied(d) }, 0)
                d.attach(token, callback)
                daemon = d
                bornAt = SystemClock.elapsedRealtime()
                val m = via ?: usedNow ?: method ?: Method.ROOT
                _state.value = State.Ready(m, probed)
                waiting?.complete(d)
                if (!Graph.recorder.active) { probed = d.probe().abilities(); _state.value = State.Ready(m, probed) }
                Graph.recorder.engineArrived()
                Graph.recorder.collect()
                Graph.keeper.onDaemonReady()
            } catch (t: Exception) { Log.w(TAG, "attach", t) }
        }
    }

    private fun Bundle.abilities() = Abilities(getInt("uid"), getBoolean("uplink"), getBoolean("downlink"), getBoolean("call"), getBoolean("mic"), getBoolean("app"))

    private var bornAt = 0L
    private var diedYoung = 0

    private fun onDied(d: IRecorderDaemon) {
        if (daemon?.asBinder() !== d.asBinder()) return
        daemon = null
        _state.value = State.Off
        if (method == null) return
        Graph.log.add("engine", "The recording engine stopped. Starting it again.")
        // One that dies young would only die again, so the next tries come from a schedule with growing pauses.
        val lived = SystemClock.elapsedRealtime() - bornAt
        if (lived > 60_000) diedYoung = 0
        val now = lived > 60_000 || Graph.recorder.active
        if (!now) diedYoung++
        // Without the engine nobody else may listen during a call, and some calls would not even be noticed. So somebody stands in at once.
        Graph.scope.launch {
            if (now && connect(method ?: return@launch)) return@launch
            Graph.keeper.standIn()
            // Android runs planned work when it likes. The next call may come before that.
            delay(20_000)
            if (!ready && method != null) Graph.keeper.engineDown()
        }
        Graph.keeper.restartEngine(if (diedYoung == 0) 0 else (15L shl diedYoung.coerceAtMost(8)))
    }

    fun reconnect() { val m = method ?: return; Graph.scope.launch { connect(m) } }

    /** Starts the daemon the given way and waits until it answers. */
    suspend fun connect(m: Method): Boolean = lock.withLock {
        if (ready) return true
        if (attempt(m)) return true
        // The chosen way does not work right now. Any other that the user has set up will do as well.
        val first = _state.value
        for (other in spares(m)) if (attempt(other)) { Graph.log.add("repair", "The engine could not be started with ${m.id}, so ${other.id} was used"); return true }
        _state.value = first
        false
    }

    private fun spares(m: Method) = Method.entries.filter {
        it != m && it.id in Graph.prefs.engineKnown.value && when (it) { Method.ROOT -> rootLikely; Method.SHIZUKU -> shizukuAllowed; Method.ADB -> adb.paired && adb.onWifi }
    }

    private suspend fun attempt(m: Method): Boolean {
        _state.value = State.Connecting(m)
        usedNow = m
        val answer = CompletableDeferred<IRecorderDaemon>().also { waiting = it }
        // A daemon that is still running reports by itself shortly after the app's process started.
        val fresh = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime() < 15_000
        var error: String? = null
        val got = (if (fresh && m != Method.SHIZUKU) withTimeoutOrNull(4000) { answer.await() } else null) ?: coroutineScope {
            val starter = async(Dispatchers.IO) { runCatching { launchDaemon(m) }.exceptionOrNull() }
            select {
                answer.onAwait { it }
                starter.onAwait { t -> if (t == null) withTimeoutOrNull(12_000) { answer.await() } else { Log.w(TAG, "start $m", t); error = t.message ?: t.javaClass.simpleName; null } }
            }.also { starter.cancel() }
        }
        waiting = null
        if (got == null && !ready) _state.value = State.Failed(m, error ?: "The engine did not answer")
        if (got == null && !ready) return false
        Graph.prefs.engineKnown.value += m.id
        return true
    }

    /** How the running engine was started, which may differ from the chosen way. */
    @Volatile private var usedNow: Method? = null

    private suspend fun launchDaemon(m: Method) {
        when (m) {
            Method.ROOT -> startAsRoot()
            Method.SHIZUKU -> startWithShizuku()
            Method.ADB -> { check(adb.paired) { "Not paired yet" }; adb.run(DaemonMain.command(ctx)) }
        }
    }

    /** Waits for the engine, starting it if needed. */
    suspend fun awaitReady(timeoutMs: Long): IRecorderDaemon? {
        if (ready) return daemon
        val m = method ?: return null
        val job = Graph.scope.async { connect(m) }
        withTimeoutOrNull(timeoutMs) { job.await() }
        return daemon?.takeIf { ready }
    }

    suspend fun hasRoot(): Boolean = withContext(Dispatchers.IO) { runCatching { su("id", 25).contains("uid=0") }.getOrDefault(false) }

    /** True when an su program exists. Asking for root itself would show a prompt. */
    val rootLikely: Boolean by lazy {
        System.getenv("PATH").orEmpty().split(':').any { java.io.File(it, "su").exists() } ||
            listOf("com.topjohnwu.magisk", "me.weishu.kernelsu", "me.bmax.apatch").any { p -> runCatching { ctx.packageManager.getPackageInfo(p, 0) }.isSuccess }
    }

    private fun su(command: String, seconds: Long): String {
        val p = ProcessBuilder("su").redirectErrorStream(true).start()
        p.outputStream.use { it.write("$command\nexit\n".toByteArray()) }
        val text = StringBuilder()
        val reader = Thread { runCatching { p.inputStream.bufferedReader().forEachLine { text.appendLine(it) } } }.apply { start() }
        if (!p.waitFor(seconds, TimeUnit.SECONDS)) { p.destroy(); error("No answer from the root manager") }
        reader.join(500)
        return text.toString()
    }

    private suspend fun startAsRoot() = withContext(Dispatchers.IO) {
        val out = su(DaemonMain.command(ctx), 30)
        check(out.contains("openacr-started")) { "Root access was not granted" }
    }

    val shizukuInstalled get() = runCatching { ctx.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0) }.isSuccess || shizukuRunning
    val shizukuRunning get() = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    val shizukuAllowed get() = shizukuRunning && runCatching { !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    suspend fun askShizuku(): Boolean {
        if (shizukuAllowed) return true
        if (!shizukuRunning) return false
        val done = CompletableDeferred<Boolean>()
        val l = Shizuku.OnRequestPermissionResultListener { _, r -> done.complete(r == PackageManager.PERMISSION_GRANTED) }
        Shizuku.addRequestPermissionResultListener(l)
        return try { Shizuku.requestPermission(7); withTimeoutOrNull(60_000) { done.await() } ?: false } finally { Shizuku.removeRequestPermissionResultListener(l) }
    }

    private val shizukuArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(ctx.packageName, ShizukuDaemon::class.java.name)).daemon(true).processNameSuffix("recorder").tag("recorder").version(version)
    }
    private val shizukuConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) { if (binder?.pingBinder() == true) onBinder(IRecorderDaemon.Stub.asInterface(binder), Method.SHIZUKU) }
        override fun onServiceDisconnected(name: ComponentName?) {}
    }

    private fun startWithShizuku() {
        check(shizukuRunning) { "Shizuku is not running" }
        check(shizukuAllowed) { "Shizuku has not allowed OpenACR yet" }
        Shizuku.bindUserService(shizukuArgs, shizukuConnection)
    }

    /** Ends the daemon and forgets how it was started. */
    suspend fun disable() = withContext(Dispatchers.IO) {
        Graph.prefs.engineMethod.value = ""
        val d = daemon
        daemon = null
        usedNow = null
        if (shizukuRunning) runCatching { Shizuku.unbindUserService(shizukuArgs, shizukuConnection, true) }
        runCatching { d?.quit() }
        _state.value = State.Off
        Graph.keeper.standDown()
    }

    /** Lets the daemon give this app the permissions the user agreed to. Returns the steps that failed. */
    suspend fun prepare(steps: List<String>): Map<String, String> = withContext(Dispatchers.IO) {
        val b = runCatching { daemon?.prepareApp(steps.toTypedArray()) }.getOrNull() ?: return@withContext steps.associateWith { "no engine" }
        steps.associateWith { b.getString(it).orEmpty() }.filterValues { it.isNotBlank() }
    }

    private const val TAG = "OpenACR.engine"
}
