package com.riyadm.openacr

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.telephony.TelephonyManager
import com.riyadm.openacr.backup.Backups
import com.riyadm.openacr.data.Contacts
import com.riyadm.openacr.data.Db
import com.riyadm.openacr.data.Library
import com.riyadm.openacr.data.ReliabilityLog
import com.riyadm.openacr.detect.CallBrain
import com.riyadm.openacr.detect.CallDirector
import com.riyadm.openacr.play.Player
import com.riyadm.openacr.priv.Privileged
import com.riyadm.openacr.record.AfterCall
import com.riyadm.openacr.record.Recorder
import com.riyadm.openacr.transcribe.Transcriber
import com.riyadm.openacr.update.Updater
import com.riyadm.openacr.util.Geo
import com.riyadm.openacr.util.Notifications
import com.riyadm.openacr.util.Prefs
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The app's long-lived parts, created once and on first use. */
@SuppressLint("StaticFieldLeak") // application context only
object Graph {
    lateinit var ctx: Context
        private set
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, t -> android.util.Log.e("OpenACR", "background task", t) })
    val prefs by lazy { Prefs(ctx) }
    val db by lazy { Db.open(ctx) }
    val log by lazy { ReliabilityLog(db, scope) }
    val contacts by lazy { Contacts(ctx) }
    val library by lazy { Library(ctx) }
    val recorder by lazy { Recorder(ctx) }
    val director by lazy { CallDirector(ctx) }
    val brain by lazy { CallBrain(CoroutineScope(SupervisorJob() + Dispatchers.Main), System::currentTimeMillis, director) }
    val afterCall by lazy { AfterCall(ctx) }
    val keeper by lazy { Keeper(ctx) }
    val geo by lazy { Geo(ctx) }
    val backups by lazy { Backups(ctx) }
    val player by lazy { Player(ctx) }
    val transcriber by lazy { Transcriber(ctx) }
    val updater by lazy { Updater(ctx) }

    fun init(context: Context) { ctx = context.applicationContext }
}

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Graph.init(this)
        Notifications.createChannels(this)
        Privileged.init(this)
        Graph.scope.launch {
            if (!Graph.prefs.onboarded.value) return@launch
            // A process can be started in the middle of a call. Picking it up comes before everything else.
            launch(Dispatchers.Main) { Graph.brain.resync() }
            if (Privileged.method != null) { Privileged.awaitReady(10_000); if (!Privileged.ready) { Graph.keeper.standIn(); Graph.keeper.restartEngine(keep = true); launch { delay(20_000); if (!Privileged.ready && Privileged.method != null) Graph.keeper.engineDown() } } }
            delay(1500)
            Graph.recorder.collect()
            delay(3000)
            Graph.keeper.check()
            Graph.keeper.schedule()
        }
    }
}

val Context.telephony: TelephonyManager get() = getSystemService(TelephonyManager::class.java)
val Context.audioManager: AudioManager get() = getSystemService(AudioManager::class.java)
