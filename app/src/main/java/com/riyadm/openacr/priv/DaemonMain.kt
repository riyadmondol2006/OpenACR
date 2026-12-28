package com.riyadm.openacr.priv

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.util.Log
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess

/** Entry point when the daemon is started by root or by the paired wireless debugging connection. */
object DaemonMain {
    /** One per installation, so engines of different phone users leave each other alone. */
    private fun name(uid: Int) = "openacr_daemon_$uid"

    @SuppressLint("PrivateApi")
    @JvmStatic
    fun main(args: Array<String>) {
        try {
            val pkg = args[0]
            val uid = args[1].toInt()
            val version = args[2].toInt()
            @Suppress("DEPRECATION") Looper.prepareMainLooper()
            replaceOlder(name(uid))
            val daemon = RecorderDaemon(pkg, uid, version)
            val announce = {
                val i = Intent(DaemonReceiver.ACTION).setPackage(pkg).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                i.putExtra("daemon", Bundle().apply { putBinder("binder", daemon) })
                ShellEnv.sendBroadcast(i, uid / 100_000)
                Unit
            }
            daemon.begin(announce)
            announce()
            Log.i(ShellEnv.TAG, "running as ${Process.myUid()} on ${Build.VERSION.SDK_INT}")
            Looper.loop()
        } catch (t: Throwable) {
            Log.e(ShellEnv.TAG, "could not start", t)
            System.err.println(t)
        }
        exitProcess(1)
    }

    /** Changes with every installation, so a daemon can be told apart from one of an earlier build. */
    fun version(p: PackageInfo) = (p.lastUpdateTime / 1000).toInt()

    private fun replaceOlder(mine: String) {
        val me = Process.myPid()
        File("/proc").listFiles()?.forEach { d ->
            val pid = d.name.toIntOrNull() ?: return@forEach
            if (pid == me) return@forEach
            val name = runCatching { File(d, "cmdline").readBytes().takeWhile { it != 0.toByte() }.toByteArray().decodeToString() }.getOrNull()
            if (name == mine) Process.killProcess(pid)
        }
    }

    /** The command a shell runs to start the daemon. It leaves the caller's process group, so it outlives it. */
    fun command(ctx: Context): String = ctx.packageManager.getPackageInfo(ctx.packageName, 0).let { command(it.applicationInfo!!.sourceDir, ctx.packageName, ctx.applicationInfo.uid, version(it)) }

    fun command(apk: String, pkg: String, uid: Int, version: Int): String {
        val run = "CLASSPATH='$apk' setsid app_process /system/bin --nice-name=${name(uid)} ${DaemonMain::class.java.name} $pkg $uid $version"
        return "for g in /sys/fs/cgroup /dev/cg2_bpf /acct /dev/memcg/apps; do echo $$ > \$g/cgroup.procs; done 2>/dev/null; $run </dev/null >/dev/null 2>&1 & sleep 0.2; echo openacr-started"
    }
}

/** Runs the same daemon inside a Shizuku user service. Shizuku creates it and passes its binder to the app. */
class ShizukuDaemon(ctx: Context) : Binder() {
    private val daemon = create(ctx)

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int) = daemon.transact(code, data, reply, flags)

    private fun create(ctx: Context): RecorderDaemon {
        val version = DaemonMain.version(ctx.packageManager.getPackageInfo(ctx.packageName, 0))
        var made: RecorderDaemon? = null
        val make = Runnable { made = RecorderDaemon(ctx.packageName, ctx.applicationInfo.uid, version).also { it.begin(null) } }
        if (Looper.myLooper() == Looper.getMainLooper()) make.run() else {
            val done = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post { try { make.run() } finally { done.countDown() } }
            done.await()
        }
        return made ?: error("daemon did not start")
    }
}
